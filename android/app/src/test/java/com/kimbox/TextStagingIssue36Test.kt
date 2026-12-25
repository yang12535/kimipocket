package com.kimbox

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient.FileChooserParams
import android.widget.CheckBox
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextStagingIssue36Test {
    @Before fun setupMime() {
        val mm = shadowOf(MimeTypeMap.getSingleton())
        mm.addExtensionMimeTypeMapping("txt", "text/plain")
        mm.addExtensionMimeTypeMapping("jpg", "image/jpeg")
        mm.addExtensionMimeTypeMapping("zip", "application/zip")
    }

    @After fun dismissDialogs() {
        while (true) {
            val d = ShadowDialog.getLatestDialog() ?: break
            if (!d.isShowing) break
            d.dismiss()
        }
    }

    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun latestRoot(): View = ShadowDialog.getLatestDialog().window!!.decorView
    private fun labels(): List<TextView> = views(latestRoot()).filterIsInstance<TextView>()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun clickableAncestor(v: View): View {
        var cur: View? = v
        while (cur != null && !cur.isClickable) cur = cur.parent as? View
        return cur ?: error("no clickable ancestor for ${v.javaClass.simpleName}")
    }

    private fun clickText(text: String) {
        val tv = labels().first { it.text.toString() == text }
        assertTrue(clickableAncestor(tv).performClick())
        idle()
    }

    private fun checkBoxForRowText(text: String): CheckBox {
        val tv = labels().first { it.text.toString() == text }
        return views(clickableAncestor(tv)).filterIsInstance<CheckBox>().single()
    }

    private fun picker(mode: Int, accept: String) = object : FileChooserParams() {
        override fun getMode() = mode
        override fun getAcceptTypes() = arrayOf(accept)
        override fun isCaptureEnabled() = false
        override fun getTitle(): CharSequence? = null
        override fun getFilenameHint(): String? = null
        override fun createIntent() = Intent()
    }

    private fun openStaging(chooser: CameraFileChooser, params: FileChooserParams) {
        chooser.show(params)
        idle()
        clickText("文件中转站")
    }

    private fun uploadButton(): TextView = labels().first { it.text.toString() == "上传" && it.isClickable }

    private fun writeStaging(name: String, content: String): File =
        File(StagingArea.dir(RuntimeEnvironment.getApplication()), name).apply {
            parentFile?.mkdirs()
            writeText(content, Charsets.UTF_8)
        }

    private fun displayName(activity: Activity, uri: Uri): String {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)!!.use { c ->
            assertTrue(c.moveToFirst())
            return c.getString(0)
        }
    }

    @Test fun plainTextShareGetsSnippetTitleAndRawTextPreview() {
        val raw = "\n林一  09:00\n第一行正文\n\n明天 10:00 交材料\n阿澈  10:05\n"
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, raw)
        val activity = Robolectric.buildActivity(ShareReceiveActivity::class.java, intent).setup().get()
        val loop = shadowOf(Looper.getMainLooper())
        for (i in 1..500) {
            loop.idle()
            if (activity.isFinishing) break
            Thread.sleep(10)
        }
        assertTrue("share import should finish cleanly", activity.isFinishing)
        val saved = StagingArea.list(activity)
        assertEquals(1, saved.size)
        assertEquals("分享正文.txt", saved.single().name)
        assertArrayEquals(raw.toByteArray(Charsets.UTF_8), saved.single().readBytes())

        val group = StagingGroups.list(activity, saved).single()
        assertFalse(group.wechat)
        assertEquals(group.body, saved.single())
        assertEquals("林一 09:00", group.title)
        assertNotEquals("分享记录", group.title)

        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        val sheet = Ui.Sheet(host, Ui.LIGHT, group.title)
        StagingViews.detail(sheet, group, group.files) {}
        sheet.show()
        var found: List<TextView> = emptyList()
        for (i in 1..250) {
            loop.idle()
            val allTv = views(sheet.dialog.window!!.decorView).filterIsInstance<TextView>()
            found = allTv.filter { it.text.toString() == raw }
            if (found.isNotEmpty()) break
            Thread.sleep(20)
        }
        assertEquals("plain text preview must render the full original string once, unsplit", 1, found.size)
        val allTexts = views(sheet.dialog.window!!.decorView).filterIsInstance<TextView>().map { it.text.toString() }
        assertFalse("sender-like line must not be turned into a header", allTexts.contains("林一"))
        assertFalse("time-like line must not be split out as its own bubble", allTexts.contains("明天 10:00 交材料"))
        sheet.dismiss()
    }

    @Test fun singleTextGroupDirectTopLevelRowUploadsOriginalTxtBytes() {
        val bodyText = "  保留首尾空格与换行\r\n第二行 🐱\n"
        val body = writeStaging("分享正文.txt", bodyText)
        StagingGroups.record(RuntimeEnvironment.getApplication(), "single-txt-1", listOf(body), body, "会议纪要草稿", false)
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: Array<Uri>? = null
        var calls = 0
        val chooser = CameraFileChooser(a, Ui.LIGHT) { result = it; calls++ }
        openStaging(chooser, picker(FileChooserParams.MODE_OPEN, "text/plain"))

        // 单段文本在顶层直接显示标题行，点一下直接交付原 .txt（不必进详情）。
        assertFalse(labels().any { it.text.toString() == "分享正文.txt" })
        clickText("会议纪要草稿")
        for (i in 1..100) {
            idle()
            if (calls > 0) break
            Thread.sleep(10)
        }
        assertEquals(1, calls)
        val uri = result!!.single()
        assertEquals("files", uri.pathSegments.first())
        assertEquals("text/plain", a.contentResolver.getType(uri))
        assertTrue(displayName(a, uri).endsWith(".txt"))
        assertArrayEquals(bodyText.toByteArray(Charsets.UTF_8), a.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
    }

    @Test fun multiFilePureTxtGroupCheckboxPacksOneTxtWithExactMergedBytes() {
        val app = RuntimeEnvironment.getApplication()
        val f1 = writeStaging("分享正文.txt", "第一段\n第二行")
        val f2 = writeStaging("摘抄A.txt", "  第二段带前导空格\n")
        val f3 = writeStaging("摘抄B.txt", "第三段🐱\n")
        // 让 mtime 倒序与原分享顺序相反：若按 mtime/目录序合并会错成 正文→B→A。
        // 必须在 record 前设置，避免触发索引自身的 modified 快照失效保护。
        assertTrue(f1.setLastModified(100_000L))
        assertTrue(f2.setLastModified(200_000L))
        assertTrue(f3.setLastModified(300_000L))
        StagingGroups.record(app, "txt-pack-3", listOf(f1, f2, f3), f1, "读书摘抄", false)
        val group = StagingGroups.list(app, StagingArea.list(app)).single()
        assertEquals(3, group.files.size)
        assertEquals(listOf(f1, f2, f3), group.textPackFiles())
        assertFalse(group.wechat)

        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: Array<Uri>? = null
        var calls = 0
        val chooser = CameraFileChooser(a, Ui.LIGHT) { result = it; calls++ }
        openStaging(chooser, picker(FileChooserParams.MODE_OPEN_MULTIPLE, "*/*"))

        val box = views(latestRoot()).filterIsInstance<CheckBox>()
            .single { it.contentDescription?.contains("全选读书摘抄") == true }
        box.performClick()
        idle()
        val upload = uploadButton()
        assertEquals("上传 1 个 TXT", upload.contentDescription)
        assertTrue(labels().any { it.text.toString().contains("已选 1 个 TXT") && it.visibility == View.VISIBLE })
        upload.performClick()

        for (i in 1..250) {
            idle()
            if (calls > 0) break
            Thread.sleep(20)
        }
        assertEquals(1, calls)
        assertEquals(1, result!!.size)
        val uri = result!!.single()
        assertEquals("texts", uri.pathSegments.first())
        assertEquals("text/plain", a.contentResolver.getType(uri))
        assertTrue(displayName(a, uri).matches(Regex("文本分享-[0-9]{8}-[0-9]{6}-[0-9]{3}-[0-9a-f]{4}\\.txt")))
        val expected = listOf("第一段\n第二行", "  第二段带前导空格\n", "第三段🐱\n").joinToString("\n\n")
        assertEquals(expected.toByteArray(Charsets.UTF_8).toList(), a.contentResolver.openInputStream(uri)!!.use { it.readBytes() }.toList())
        // 原始文件不被打包消耗或删除。
        for (f in listOf(f1, f2, f3)) assertTrue(f.isFile)
    }

    @Test fun pureTxtGroupDetailSingleModePacksWholeGroupAsOneTxt() {
        val app = RuntimeEnvironment.getApplication()
        val b = writeStaging("分享正文.txt", "甲段")
        val extra = writeStaging("补充.txt", "乙段")
        StagingGroups.record(app, "txt-pack-detail", listOf(b, extra), b, "双段笔记", false)
        val group = StagingGroups.list(app, listOf(b, extra)).single()

        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: Array<Uri>? = null
        var calls = 0
        val chooser = CameraFileChooser(a, Ui.LIGHT) { result = it; calls++ }
        openStaging(chooser, picker(FileChooserParams.MODE_OPEN, "text/plain"))
        clickText("双段笔记")
        assertTrue(labels().any { it.text.toString() == "整组打包为 TXT 上传" })
        clickText("整组打包为 TXT 上传")
        for (i in 1..250) {
            idle()
            if (calls > 0) break
            Thread.sleep(20)
        }
        assertEquals(1, calls)
        val uri = result!!.single()
        assertEquals("texts", uri.pathSegments.first())
        assertEquals("text/plain", a.contentResolver.getType(uri))
        val expected = listOf("甲段", "乙段").joinToString("\n\n")
        assertEquals(expected, a.contentResolver.openInputStream(uri)!!.bufferedReader(Charsets.UTF_8).readText())
    }

    @Test fun textGroupContainingPhotoIsNotTxtPackableAndKeepsAllAttachments() {
        val app = RuntimeEnvironment.getApplication()
        val b = writeStaging("分享正文.txt", "照片说明\n正文")
        val extra = writeStaging("附注.txt", "补充文字")
        val photo = File(StagingArea.dir(app), "实拍图.jpg").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1, 2, 3, 4)) }
        StagingGroups.record(app, "mixed-photo-txt", listOf(b, extra, photo), b, "带图笔记", false)

        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: Array<Uri>? = null
        var calls = 0
        val chooser = CameraFileChooser(a, Ui.LIGHT) { result = it; calls++ }
        openStaging(chooser, picker(FileChooserParams.MODE_OPEN_MULTIPLE, "*/*"))

        // 含 .jpg 的组顶层仍可整组勾选，但按散件交付（不合并 TXT）；详情也没有 TXT 打包按钮。
        val groupBox = views(latestRoot()).filterIsInstance<CheckBox>().firstOrNull {
            it.contentDescription?.contains("带图笔记") == true
        }
        assertNotNull(groupBox)
        groupBox!!.performClick()
        idle()
        assertEquals("上传 3 项", uploadButton().contentDescription)
        clickText("带图笔记")
        assertFalse(labels().any { it.text.toString().contains("打包为 TXT") })

        val boxes = views(latestRoot()).filterIsInstance<CheckBox>()
        assertEquals(3, boxes.size)
        assertTrue(boxes.all { it.isChecked })
        val upload = uploadButton()
        assertEquals("上传 3 项", upload.contentDescription)
        upload.performClick()
        for (i in 1..100) {
            idle()
            if (calls > 0) break
            Thread.sleep(10)
        }
        assertEquals(1, calls)
        val uris = result!!.toList()
        assertEquals(3, uris.size)
        assertTrue(uris.all { it.pathSegments.first() == "files" })
        assertEquals(setOf(b.name, extra.name, photo.name), uris.map { it.lastPathSegment }.toSet())
    }

    @Test fun textPackageProviderBoundariesAndPurge() {
        val app = RuntimeEnvironment.getApplication()
        val f = writeStaging("正文.txt", "内容甲")
        val pkg = TextPackage.create(app, listOf(f)) { false }
        assertTrue(TextPackage.isPackage(app, pkg))
        val goodUri = StagingProvider.textPackageUri(app, pkg)
        assertEquals("text/plain", app.contentResolver.getType(goodUri))
        assertEquals("内容甲", app.contentResolver.openInputStream(goodUri)!!.bufferedReader().readText())

        // 非 text-packages 目录下即使文件名形似成品包，也拒绝发放 URI。
        val fakeName = "文本分享-20990101-000000-001-abcd.txt"
        assertFalse(File(TextPackage.dir(app), fakeName).exists())
        val fakeInStaging = writeStaging(fakeName, "不应被当包")
        assertThrows(IllegalArgumentException::class.java) {
            StagingProvider.textPackageUri(app, fakeInStaging)
        }
        val forged = Uri.Builder().scheme("content").authority(StagingProvider.authority(app))
            .appendPath("texts").appendPath(fakeInStaging.name).build()
        assertNull(app.contentResolver.getType(forged))
        assertThrows(FileNotFoundException::class.java) {
            app.contentResolver.openInputStream(forged)
        }
        // 即使伪造 URI 的名字撞上真成品包名，fileFor 也只锚定 text-packages 目录，不会读到中转站同名文件。
        val sameNameForged = Uri.Builder().scheme("content").authority(StagingProvider.authority(app))
            .appendPath("texts").appendPath(pkg.name).build()
        assertEquals("内容甲", app.contentResolver.openInputStream(sameNameForged)!!.bufferedReader().readText())
        // 临时 TXT 目录里也不接受符号链接或子目录伪造包名。
        val linkTarget = writeStaging("outside-target.txt", "link target")
        val link = File(TextPackage.dir(app), "文本分享-20990101-000000-000-abcd.txt")
        java.nio.file.Files.createSymbolicLink(link.toPath(), linkTarget.toPath())
        assertFalse(TextPackage.isPackage(app, link))
        assertNull(app.contentResolver.getType(
            Uri.Builder().scheme("content").authority(StagingProvider.authority(app))
                .appendPath("texts").appendPath(link.name).build()
        ))

        val keep = TextPackage.create(app, listOf(f)) { false }
        assertTrue(pkg.setLastModified(System.currentTimeMillis() - 25L * 3600 * 1000))
        val unrelated = File(TextPackage.dir(app), "readme.txt").apply { writeText("keep me"); setLastModified(1L) }
        TextPackage.purge(app)
        assertFalse(pkg.exists())
        assertTrue(keep.exists())
        assertTrue(unrelated.exists())
        assertTrue(link.exists() || java.nio.file.Files.isSymbolicLink(link.toPath())) // 非成品普通文件/软链不被 purge 删
    }

    @Test fun strictUtf8PackagingMergesExactBytesAndRejectsBadEncodingAtomically() {
        val app = RuntimeEnvironment.getApplication()
        val sdir = StagingArea.dir(app).apply { mkdirs() }
        val raw1 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "  标题\r\n第一段 😀".toByteArray(Charsets.UTF_8)
        val raw2 = "第二段\n".toByteArray(Charsets.UTF_8)
        val f1 = File(sdir, "exact-a.txt").apply { writeBytes(raw1) }
        val f2 = File(sdir, "exact-b.txt").apply { writeBytes(raw2) }
        val merged = TextPackage.create(app, listOf(f1, f2)) { false }
        assertTrue((raw1 + "\n\n".toByteArray(Charsets.UTF_8) + raw2).contentEquals(merged.readBytes()))

        val bad = File(sdir, "bad-encoding.txt").apply { writeBytes(byteArrayOf('a'.code.toByte(), 0xC0.toByte(), 0xAF.toByte())) }
        val outDir = TextPackage.dir(app)
        val beforeNames = outDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertThrows(TextEncodingException::class.java) {
            TextPackage.create(app, listOf(f1, bad)) { false }
        }
        val afterNames = outDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals("失败打包不得在缓存目录留下任何临时或半成品文件", beforeNames, afterNames)
        assertTrue("源文件内容不被改写", raw1.contentEquals(f1.readBytes()))
    }

    @Test fun txtPackRejectsFileReplacedBetweenPickerRenderAndClick() {
        val app = RuntimeEnvironment.getApplication()
        val b = writeStaging("分享正文.txt", "原始正文")
        val extra = writeStaging("补充.txt", "原始补充")
        StagingGroups.record(app, "txt-toctou-ui", listOf(b, extra), b, "待验笔记", false)
        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: Array<Uri>? = null
        var calls = 0
        val chooser = CameraFileChooser(a, Ui.LIGHT) { result = it; calls++ }
        openStaging(chooser, picker(FileChooserParams.MODE_OPEN_MULTIPLE, "*/*"))

        val box = views(latestRoot()).filterIsInstance<CheckBox>()
            .single { it.contentDescription?.contains("全选待验笔记") == true }
        box.performClick()
        idle()
        assertEquals("上传 1 个 TXT", uploadButton().contentDescription)

        assertTrue(StagingArea.delete(app, extra))
        writeStaging("补充.txt", "同名新内容")
        ShadowToast.reset()
        uploadButton().performClick()
        idle()

        assertEquals("同名替换不得交付旧选择", 0, calls)
        assertNull(result)
        assertEquals("所选文件已变化，请重新选择", ShadowToast.getTextOfLatestToast())
    }

    @Test fun textPackageCreateRejectsStaleSnapshotEvenWithSameSizeAndMtime() {
        val app = RuntimeEnvironment.getApplication()
        val f = writeStaging("同名.txt", "AAAA")
        StagingGroups.record(app, "stale-snap", listOf(f), f, null, false)
        val group = StagingGroups.list(app, listOf(f)).single()
        val ordered = group.textPackFiles()
        val snaps = StagingFiles.snapshot(ordered)

        val oldMtime = f.lastModified()
        assertTrue(f.delete())
        val recreated = writeStaging("同名.txt", "BBBB")
        assertEquals(f.absolutePath, recreated.absolutePath)
        assertTrue(recreated.setLastModified(oldMtime))

        val outDir = TextPackage.dir(app)
        val beforeNames = outDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val staleErr = assertThrows(java.io.IOException::class.java) {
            TextPackage.create(app, listOf(recreated), expectedSnapshots = snaps,
                expectedGroupId = group.id, expectedBody = group.body) { false }
        }
        assertEquals("文件已变化", staleErr.message)

        val freshSnaps = StagingFiles.snapshot(listOf(recreated))
        assertThrows(java.io.IOException::class.java) {
            TextPackage.create(app, listOf(recreated), expectedSnapshots = freshSnaps,
                expectedGroupId = "batch:wrong-group", expectedBody = recreated) { false }
        }
        val afterNames = outDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals(beforeNames, afterNames)
    }

    @Test fun purgeRemovesOnlyExpiredHiddenPackingTempFiles() {
        val app = RuntimeEnvironment.getApplication()
        val root = TextPackage.dir(app).apply { mkdirs() }
        val now = System.currentTimeMillis()
        val staleTmp = File(root, ".packing-123e4567-e89b-12d3-a456-426614174000.tmp").apply {
            writeText("partial"); setLastModified(now - 25L * 3600 * 1000)
        }
        val staleNonUuidTmp = File(root, ".packing-deadbeef-stale.tmp").apply {
            writeText("partial"); setLastModified(now - 25L * 3600 * 1000)
        }
        val freshTmp = File(root, ".packing-active.tmp").apply {
            writeText("active"); setLastModified(now)
        }
        val keepTxt = File(root, "notes.txt").apply { writeText("keep"); setLastModified(1L) }

        TextPackage.purge(app)

        assertFalse(staleTmp.exists())
        assertTrue("名称不符合实际 UUID 规则的隐藏文件不应被宽泛前缀清掉", staleNonUuidTmp.exists())
        assertTrue(freshTmp.exists())
        assertTrue(keepTxt.exists())
    }

    @Test fun deletedBodyFallsBackToGenericTitleAndBodyLessBatchKeepsSubject() {
        val app = RuntimeEnvironment.getApplication()
        val body = writeStaging("分享正文.txt", "敏感摘要首行\n内容")
        val extra = writeStaging("附件说明.txt", "附件内容")
        val p1 = writeStaging("散件一.txt", "一")
        val p2 = writeStaging("散件二.txt", "二")
        StagingGroups.record(app, "with-body", listOf(body, extra), body, null, false)
        StagingGroups.record(app, "no-body", listOf(p1, p2), null, "普通文件组", false)
        val before = StagingGroups.list(app, listOf(body, extra)).single()
        assertEquals("敏感摘要首行", before.title)

        assertTrue(StagingArea.delete(app, body))
        val prefs = app.getSharedPreferences("staging-groups", android.content.Context.MODE_PRIVATE)
        assertFalse("正文删除后私有索引残留标题也必须清掉摘要", prefs.getString(extra.name, null).orEmpty().contains("敏感摘要"))
        assertTrue(prefs.getString(extra.name, null).orEmpty().contains("分享文件"))
        val groups = StagingGroups.list(app, StagingArea.list(app))
        val remaining = groups.single { extra in it.files }
        assertEquals("分享文件", remaining.title)
        assertFalse(remaining.title.contains("敏感摘要"))
        assertTrue(remaining.grouped)
        assertNull(remaining.body)
        assertEquals(1, remaining.files.size)

        val plain = groups.single { p1 in it.files }
        assertEquals("普通文件组", plain.title)
        assertTrue(plain.grouped)
        assertEquals(2, plain.files.size)

        // 原本无正文的文件组删掉一个普通附件时，剩余成员的主题不得被误清成「分享文件」。
        assertTrue(StagingArea.delete(app, p2))
        val afterPartialDelete = StagingGroups.list(app, StagingArea.list(app)).single { p1 in it.files }
        assertEquals("普通文件组", afterPartialDelete.title)
        assertTrue(prefs.getString(p1.name, null).orEmpty().contains("普通文件组"))
    }

    @Test fun crossPageSameNameReplacementPrunesHiddenOldSelectionAndClosesOldSheet() {
        val app = RuntimeEnvironment.getApplication()
        val a = writeStaging("甲正文.txt", "原始甲正文")
        StagingGroups.record(app, "cross-a", listOf(a), a, "甲组标题", false)
        val b1 = writeStaging("乙正文.txt", "乙组正文内容")
        val b2 = writeStaging("乙补充.txt", "乙组补充内容")
        StagingGroups.record(app, "cross-b", listOf(b1, b2), b1, "乙组笔记", false)

        val host = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: Array<Uri>? = null
        var calls = 0
        val chooser = CameraFileChooser(host, Ui.LIGHT) { result = it; calls++ }
        openStaging(chooser, picker(FileChooserParams.MODE_OPEN_MULTIPLE, "text/plain"))

        // 1) 勾选单文件甲组 A；随后删除并同名重导 A。
        checkBoxForRowText("甲组标题").performClick()
        idle()
        assertEquals("上传 1 项", uploadButton().contentDescription)
        assertTrue(a.delete())
        val replacementA = writeStaging("甲正文.txt", "同名重导的全新甲内容-用户没见过")
        StagingGroups.record(app, "cross-a2", listOf(replacementA), replacementA, "甲组标题二", false)

        // 2) 进入另一组 B 的详情：切页 prune 必须移除旧 A，而不是用新渲染快照认领 A'。
        clickText("乙组笔记")
        assertEquals("部分已选文件已变化，已取消勾选", ShadowToast.getTextOfLatestToast())
        assertFalse("尚未选择时上传按钮禁用", uploadButton().isEnabled)

        // 只勾 B 组正文并上传：只能交付 B 的原文件，绝不能夹带用户没看见的同名新 A。
        checkBoxForRowText(b1.name).performClick()
        idle()
        assertEquals("上传 1 项", uploadButton().contentDescription)
        uploadButton().performClick()
        for (i in 1..100) {
            idle()
            if (calls > 0) break
            Thread.sleep(10)
        }
        assertEquals(1, calls)
        val uris = result!!.toList()
        assertEquals(1, uris.size)
        assertEquals(b1.name, uris.single().lastPathSegment)
        assertEquals("乙组正文内容", host.contentResolver.openInputStream(uris.single())!!.bufferedReader(Charsets.UTF_8).readText())
        assertTrue("同名新 A 仍在原处未被改动", replacementA.readText().contains("同名重导"))

        // 3) 反向顺序：先勾选 A 进入 B 详情，再在 B 详情打开后替换 A（不触发切页 prune）→ 点上传拒绝且先关旧弹窗。
        val host2 = Robolectric.buildActivity(Activity::class.java).setup().get()
        var calls2 = 0
        var result2: Array<Uri>? = null
        val chooser2 = CameraFileChooser(host2, Ui.LIGHT) { result2 = it; calls2++ }
        openStaging(chooser2, picker(FileChooserParams.MODE_OPEN_MULTIPLE, "text/plain"))
        checkBoxForRowText("甲组标题二").performClick()
        idle()
        clickText("乙组笔记")
        val oldDetailDialog = ShadowDialog.getLatestDialog()
        assertTrue(oldDetailDialog.isShowing)

        assertTrue(StagingArea.delete(host2, replacementA))
        writeStaging("甲正文.txt", "再次同名替换的甲")
        ShadowToast.reset()
        uploadButton().performClick()
        idle()

        assertEquals(0, calls2)
        assertNull(result2)
        assertEquals("所选文件已变化，请重新选择", ShadowToast.getTextOfLatestToast())
        assertFalse("刷新选择器前必须先关闭旧详情弹窗，取消新面板后不能露出旧弹窗", oldDetailDialog.isShowing)

        clickText("取消")
        assertFalse("取消重开的选择器后无残留旧弹窗", ShadowDialog.getLatestDialog()?.isShowing == true)
    }

    @Test fun deletedUnselectedSiblingDoesNotTurnRemainingSubsetIntoWholeTxtPackage() {
        val app = RuntimeEnvironment.getApplication()
        val b = writeStaging("缩减正文.txt", "第一段正文")
        val extra1 = writeStaging("缩减附件1.txt", "第二段")
        val extra2 = writeStaging("缩减附件2.txt", "第三段")
        StagingGroups.record(app, "shrink-batch", listOf(b, extra1, extra2), b, "三段笔记", false)

        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: Array<Uri>? = null
        var calls = 0
        val chooser = CameraFileChooser(a, Ui.LIGHT) { result = it; calls++ }
        openStaging(chooser, picker(FileChooserParams.MODE_OPEN_MULTIPLE, "text/plain"))
        clickText("三段笔记")
        checkBoxForRowText(b.name).performClick()
        checkBoxForRowText(extra1.name).performClick()
        idle()
        assertEquals("上传 2 项", uploadButton().contentDescription)

        // 在详情页打开期间删掉未勾选的第三段，再返回列表触发重绘。
        assertTrue(StagingArea.delete(app, extra2))
        clickText("返回")
        assertEquals("batchSize 仍是 3、现存成员只剩 2 时不得自动按整组 TXT 合并", "上传 2 项", uploadButton().contentDescription)
        uploadButton().performClick()
        for (i in 1..100) {
            idle()
            if (calls > 0) break
            Thread.sleep(10)
        }
        assertEquals(1, calls)
        assertEquals(2, result!!.size)
        assertTrue(result!!.all { it.pathSegments.first() == "files" })
        assertEquals(setOf(b.name, extra1.name), result!!.map { it.lastPathSegment }.toSet())
    }

    @Test fun zipOnlyShrunkWechatGroupNeverDeliversNonZipLooseFilesOrOffersWholeZip() {
        val app = RuntimeEnvironment.getApplication()
        val body = writeStaging("微信正文.txt", "微信聊天导出正文")
        val photo = File(StagingArea.dir(app), "照片附件.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val zipFile = File(StagingArea.dir(app), "资料压缩包.zip").apply { writeBytes(byteArrayOf(0x50, 0x4B, 3, 4, 9)) }
        StagingGroups.record(app, "zip-shrink-w", listOf(body, photo, zipFile), body, "残缺旅行记录", true,
            listOf("分享正文.txt", "照片.jpg", "资料.zip"), true)

        // 另一个只剩非 zip 文件的残缺微信组：在仅收 zip 的选择器里不应作为可勾散件出现。
        val body2 = writeStaging("纯文本微信正文.txt", "另一组正文")
        val photo2 = File(StagingArea.dir(app), "纯图片.jpg").apply { writeBytes(byteArrayOf(7, 7, 7)) }
        StagingGroups.record(app, "zip-shrink-w2", listOf(body2, photo2), body2, "纯非zip残缺组", true)
        assertTrue(StagingArea.delete(app, photo2))
        assertTrue(StagingArea.delete(app, photo)) // 第一组删掉 1 个附件（batchSize 仍 3，现存 2）

        val a = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result: Array<Uri>? = null
        var calls = 0
        val chooser = CameraFileChooser(a, Ui.LIGHT) { result = it; calls++ }
        openStaging(chooser, picker(FileChooserParams.MODE_OPEN_MULTIPLE, "application/zip"))

        assertFalse("全部现存文件都不符合 zip accept 的残缺微信组不出现在列表里", labels().any { it.text.toString() == "纯非zip残缺组" })
        assertTrue("残缺微信组没有整组全选 CheckBox", views(latestRoot()).filterIsInstance<CheckBox>().isEmpty())
        clickText("残缺旅行记录")

        val texts = labels().map { it.text.toString() }
        assertFalse(texts.contains("整组上传 ZIP"))
        assertFalse(texts.contains("选择整组（ZIP）"))
        assertFalse("ZIP-only 输入框里残缺微信组的 .txt 正文不得作为散件列出", texts.contains(body.name))
        assertTrue(texts.contains(zipFile.name))

        clickText(zipFile.name)
        assertTrue(uploadButton().isEnabled)
        uploadButton().performClick()
        for (i in 1..100) {
            idle()
            if (calls > 0) break
            Thread.sleep(10)
        }
        assertEquals(1, calls)
        assertEquals(1, result!!.size)
        val uri = result!!.single()
        assertEquals("files", uri.pathSegments.first())
        assertEquals(zipFile.name, uri.lastPathSegment)
        assertEquals("application/zip", a.contentResolver.getType(uri))
        assertTrue(zipFile.readBytes().contentEquals(a.contentResolver.openInputStream(uri)!!.use { it.readBytes() }))
    }

    @Test fun singleModeIncompleteOrLegacyTextGroupHasNoWholePackButton() {
        val app = RuntimeEnvironment.getApplication()
        val b = writeStaging("缩文正文.txt", "第一段")
        val extra = writeStaging("缩文附件.txt", "第二段")
        val removed = writeStaging("缩文附件2.txt", "第三段")
        StagingGroups.record(app, "single-shrink-txt", listOf(b, extra, removed), b, "残缺双段", false)
        assertTrue(StagingArea.delete(app, removed))

        // 旧版非微信组索引没有 batchSize / position：按散件交付，不冒充完整批次整组打包。
        val l1 = writeStaging("旧正文.txt", "旧正文内容")
        val l2 = writeStaging("旧附件.txt", "旧附件内容")
        val snaps = StagingFiles.snapshot(listOf(l1, l2))
        val prefs = app.getSharedPreferences("staging-groups", android.content.Context.MODE_PRIVATE).edit()
        for ((i, s) in snaps.withIndex()) {
            prefs.putString(s.file.name, org.json.JSONObject()
                .put("batch", "legacy-txt").put("title", "旧版纯文本组")
                .put("wechat", false).put("body", i == 0).put("size", s.size)
                .put("modified", s.modified.toMillis()).put("key", s.fileKey.orEmpty()).toString())
        }
        prefs.apply()

        val a1 = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result1: Array<Uri>? = null
        var calls1 = 0
        CameraFileChooser(a1, Ui.LIGHT) { result1 = it; calls1++ }.let { chooser ->
            openStaging(chooser, picker(FileChooserParams.MODE_OPEN, "text/plain"))
        }
        clickText("残缺双段")
        assertFalse("残缺组单选详情不得出现整组 TXT 按钮", labels().any { it.text.toString() == "整组打包为 TXT 上传" })
        clickText(b.name)
        for (i in 1..100) {
            idle()
            if (calls1 > 0) break
            Thread.sleep(10)
        }
        assertEquals(1, calls1)
        assertEquals(1, result1!!.size)
        assertEquals("files", result1!!.single().pathSegments.first())
        assertEquals(b.name, result1!!.single().lastPathSegment)
        assertEquals("第一段", a1.contentResolver.openInputStream(result1!!.single())!!.bufferedReader().readText())

        val a2 = Robolectric.buildActivity(Activity::class.java).setup().get()
        var result2: Array<Uri>? = null
        var calls2 = 0
        CameraFileChooser(a2, Ui.LIGHT) { result2 = it; calls2++ }.let { chooser ->
            openStaging(chooser, picker(FileChooserParams.MODE_OPEN, "text/plain"))
        }
        clickText("旧版纯文本组")
        assertFalse("无 batchSize 的旧批次单选详情不得出现整组 TXT 按钮", labels().any { it.text.toString() == "整组打包为 TXT 上传" })
        clickText(l1.name)
        for (i in 1..100) {
            idle()
            if (calls2 > 0) break
            Thread.sleep(10)
        }
        assertEquals(1, calls2)
        assertEquals("files", result2!!.single().pathSegments.first())
        assertEquals(l1.name, result2!!.single().lastPathSegment)
    }
}
