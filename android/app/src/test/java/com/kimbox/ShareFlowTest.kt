package com.kimbox

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.text.SpannableString
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareFlowTest {
    private val body = "  甲\r\n消息🪴\n\n收到\n收到\n"
    private val png = Uri.parse("content://dummy/photo.png")
    private val zip = Uri.parse("content://dummy/docs.zip")
    @Test fun plain() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, SpannableString(body))
        val activity = Robolectric.buildActivity(ShareReceiveActivity::class.java, intent).setup().get()
        val loop = shadowOf(Looper.getMainLooper())
        for (i in 1..200) {
            loop.idle()
            if (activity.isFinishing) break
            Thread.sleep(10)
        }
        val file = StagingArea.list(activity).single()
        assertEquals("分享正文.txt",file.name)
        assertEquals(body,file.readText())
        val uri = StagingArea.uriFor(activity,file)!!
        shadowOf(android.webkit.MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping("txt","text/plain")
        assertEquals("text/plain",activity.contentResolver.getType(uri))
        assertEquals(body,activity.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
    }
    @Test fun wechatMail() {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("message/rfc822")
            .putExtra(Intent.EXTRA_TEXT,body).putExtra(Intent.EXTRA_SUBJECT,"主题")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM,arrayListOf(png,zip))
        val items = SharedItem.collect(intent)
        assertEquals(body,(items.first() as SharedItem.Body).text)
        assertEquals(listOf(png,zip),items.drop(1).map{(it as SharedItem.Attachment).uri})
        intent.clipData = ClipData("files",arrayOf("*/*"),ClipData.Item(body,null,null,png)).apply { addItem(ClipData.Item(zip)) }
        assertEquals(3,SharedItem.collect(intent).size)
    }
    @Test fun attachmentOnly() {
        val intent = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM,png)
        intent.clipData = ClipData.newRawUri("img",png)
        assertEquals(png,(SharedItem.collect(intent).single() as SharedItem.Attachment).uri)
    }
    @Test fun htmlOnly() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/html").putExtra(Intent.EXTRA_HTML_TEXT,"甲&amp;乙<br>内容")
        assertEquals("甲&乙\n内容",(SharedItem.collect(intent).single() as SharedItem.Body).text)
    }
    @Test fun exactUtf8LimitAndRollback() {
        val app = RuntimeEnvironment.getApplication()
        val bytes = body.toByteArray().size.toLong()
        fun save(limit: Long) = StagingArea.importItem(app,SharedItem.Body(body),{false},{_,_->},limit,"test")
        assertTrue(save(bytes-1) is StagingImportResult.Failure)
        val pending = save(bytes) as StagingImportResult.Success
        assertEquals(body,pending.file.readText())
        assertTrue(StagingArea.list(app).isEmpty())
        StagingFiles.deleteBatch(StagingArea.dir(app),"test")
        assertFalse(pending.file.exists())
    }

    @Test fun groupsSurviveSortingAndPartialDeletion() {
        val app = RuntimeEnvironment.getApplication()
        fun write(name:String) = java.io.File(StagingArea.dir(app),name).apply { writeText(name) }
        val first = write("a.txt")
        val second = write("b.txt")
        val archive = write("a.zip")
        val legacy = write("old.txt")
        StagingGroups.record(app,"x",listOf(archive, first),first,"同名")
        StagingGroups.record(app,"y",listOf(second),second,"同名")
        val groups = StagingGroups.list(app,listOf(archive,second,legacy,first))
        assertEquals(3,groups.size)
        assertEquals(listOf(first,archive),groups.first().files)
        assertEquals(first,groups.first().body)
        assertFalse(groups.last().grouped)
        assertTrue(StagingArea.delete(app,first))
        assertNull(StagingGroups.list(app,listOf(archive)).single().body)
        write("a.txt")
        assertFalse(StagingGroups.list(app,listOf(first)).single().grouped)
        StagingArea.clear(app)
        assertTrue(app.getSharedPreferences("staging-groups",0).all.isEmpty())
    }
    @Test fun changedFileNeverInheritsBody() {
        val app = RuntimeEnvironment.getApplication()
        val file = java.io.File(StagingArea.dir(app),"a.txt").apply{ writeText("hello") }
        StagingGroups.record(app,"x",listOf(file),file,"标题")
        file.writeText("changed file")
        assertFalse(StagingGroups.list(app,listOf(file)).single().grouped)
    }

    @Test fun managementListOpensGroupAndFileActions() {
        val a = Robolectric.buildActivity(MainActivity::class.java).get()
        fun file(name:String) = java.io.File(StagingArea.dir(a),name).apply { writeText("甲  11:30\n\n你好") }
        val body = file("正文.txt")
        val zip = file("test.zip")
        StagingGroups.record(a,"g",listOf(body,zip),body,"聊天详情")
        MainActivity::class.java.getDeclaredMethod("showStagingManager").apply { isAccessible = true }.invoke(a)
        fun views(v:android.view.View):List<android.view.View> = listOf(v) + if (v is android.view.ViewGroup) (0 until v.childCount).flatMap{views(v.getChildAt(it))} else emptyList()
        fun labels() = views(org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView).filterIsInstance<android.widget.TextView>()
        fun click(s:String) {
            var view:android.view.View = labels().first{it.text.toString()==s}
            while(!view.isClickable) view=view.parent as android.view.View
            assertTrue(view.performClick())
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertFalse(labels().any{it.text.toString()=="test.zip"})
        click("聊天详情")
        assertTrue(labels().any{it.text.toString()=="正文.txt"})
        click("test.zip")
        assertTrue(labels().any{it.text.toString()=="复制路径"})
        click("返回")
        assertTrue(labels().any{it.text.toString()=="返回中转站"})
    }

    @Test fun packedChatIsOneReadableZipWithIndexedOriginals() {
        val app = RuntimeEnvironment.getApplication()
        val root = StagingArea.dir(app)
        val original = "—————  2026-12-22  —————\n\n甲  08:52\n\n[文件: 预算.pdf]\n\n乙  09:00\n\n[图片]"
        val body = java.io.File(root,"分享正文.txt").apply {writeText(original)}
        val pdf = java.io.File(root,"预算 (1).pdf").apply {writeText("example")}
        java.io.File(root,"无关.txt").writeText("private")
        val files=listOf(body,pdf)
        StagingGroups.record(app,"abc",files,body,"聊天记录",true,listOf(body.name,"预算.pdf"))
        val group=StagingGroups.list(app,files).single()
        val archive=ChatArchive.create(app,group){false}
        java.util.zip.ZipFile(archive).use { zip ->
            assertEquals(4,zip.size())
            fun read(path:String) = zip.getInputStream(zip.getEntry(path)).reader().readText()
            assertEquals(original, read("original.txt"))
            val messages=read("messages.jsonl").lineSequence().filter{it.isNotBlank()}.map{org.json.JSONObject(it)}.toList()
            assertEquals("甲",messages[1].getString("sender"))
            assertEquals("example",read(messages[1].getString("attachment")))
            assertFalse(messages[2].has("attachment"))
            assertFalse(read("README.md").contains("无关"))
        }
        val uri=StagingProvider.archiveUri(app,archive)
        assertEquals("application/zip",app.contentResolver.getType(uri))
        assertArrayEquals(archive.readBytes(),app.contentResolver.openInputStream(uri)!!.use{it.readBytes()})
        assertEquals(3,StagingArea.list(app).size)
        archive.setLastModified(1L)
        ChatArchive.purge(app)
        assertFalse(archive.exists())
    }

    @Test fun cancelledAndChangedChatProduceNoArchive() {
        val app=RuntimeEnvironment.getApplication()
        val body=java.io.File(StagingArea.dir(app),"body.txt").apply{writeText("你好")}
        val files=listOf(body)
        StagingGroups.record(app,"id",files,body,"聊天记录",true)
        val group=StagingGroups.list(app,files).single()
        var checks=0
        assertThrows(StagingCancelledException::class.java){ ChatArchive.create(app,group){++checks>3} }
        body.writeText("different")
        assertThrows(java.io.IOException::class.java){ ChatArchive.create(app,group){false} }
        assertTrue(ChatArchive.dir(app).listFiles().orEmpty().isEmpty())
    }

    @Test fun mixedMailBundleRoundTrip() {
        val context=RuntimeEnvironment.getApplication()
        val root=StagingArea.dir(context)
        val apps=setOf(0,1,2,6)
        val attachments=(0..48).map { i ->
            val name=if (i in apps) "file-$i.pdf" else "photo-${100-i}.jpg"
            java.io.File(root,name).apply { writeText("bytes-$i");setLastModified(5000000L) }
        }
        val body=java.io.File(root,"body.txt").apply{
            writeText(attachments.mapIndexed { i,f ->
                val text=if(i in apps) "[应用消息: QQ(请在附件中查看)]" else "[图片: ${f.name}(请在附件中查看)]"
                "甲  10:00\n\n$text"
            }.joinToString("\n\n"))
        }
        val files=listOf(body)+attachments
        StagingGroups.record(context,"bundle-id",files,body,"聊天记录",true,files.map { it.name })
        val group=StagingGroups.list(context,files.reversed()).single()
        assertEquals(attachments,group.attachmentOrder)
        val archive=ChatArchive.create(context,group){false}
        java.util.zip.ZipFile(archive).use { zip ->
            fun read(path:String) = zip.getInputStream(zip.getEntry(path)).reader().readText()
            assertEquals(body.readText(),read("original.txt"))
            assertEquals(52,zip.size())
            val rows=read("messages.jsonl").trimEnd().lines().map { org.json.JSONObject(it) }
            assertEquals(49, rows.size)
            for ((i,row) in rows.withIndex()) {
                val path="attachments/${(i+1).toString().padStart(3,'0')}-${attachments[i].name}"
                assertEquals("bytes-$i",read(path))
                val paths=row.getJSONArray("attachments")
                if(i in apps) {
                    assertEquals(0,paths.length())
                    assertFalse(row.has("attachment"))
                    assertEquals(path,row.getString("attachment_candidate"))
                } else {
                    assertEquals(path,paths.getString(0))
                    assertEquals(path,row.getString("attachment"))
                    assertFalse(row.has("attachment_candidate"))
                }
            }
            assertEquals(4,read("README.md").lines().count{ it.contains("归属未确认") })
        }
        assertNull(StagingGroups.list(context,files.dropLast(1)).single().attachmentOrder)
        StagingGroups.record(context,"incomplete",files,body,"聊天记录",true,complete=false)
        assertNull(StagingGroups.list(context,files).single().attachmentOrder)
    }
}
