package com.kimbox

import android.app.Dialog
import android.graphics.*
import android.os.Looper
import android.view.*
import android.widget.*
import android.webkit.WebChromeClient.FileChooserParams
import android.content.Intent
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.TimeUnit

// Android 14 在无实体存储卷的测试环境里无法查询所有文件访问权限。
@Implements(android.os.Environment::class)
class PreviewEnvironment : org.robolectric.shadows.ShadowEnvironment() {
    companion object {
        @JvmStatic @Implementation(minSdk = 30)
        fun isExternalStorageManager() = true
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], shadows=[PreviewEnvironment::class], qualifiers="zh-rCN-w390dp-h844dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiPreviewTest {
    fun latest() = ShadowDialog.getLatestDialog()
    fun views(v:View):List<View> = listOf(v) + if(v is ViewGroup)(0 until v.childCount).flatMap {views(v.getChildAt(it))} else emptyList()
    fun labels()=views(latest().window!!.decorView).filterIsInstance<TextView>()
    fun idle()=shadowOf(Looper.getMainLooper()).idleFor(64,TimeUnit.MILLISECONDS)
    fun outDir():File = (System.getProperty("kimipocket.uiPreviewOutDir")?.let(::File) ?: File("build/ui-preview")).apply { mkdirs() }
    fun click(t:String) {
        var v:View=labels().first{it.text.toString()==t}
        while(!v.isClickable) v=v.parent as View
        assertTrue(v.performClick());idle()
    }
    fun snap(name:String,dialog:Dialog=latest()) {
        idle()
        val v=dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val dm=v.resources.displayMetrics
        v.measure(View.MeasureSpec.makeMeasureSpec(dm.widthPixels,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(dm.heightPixels-100,View.MeasureSpec.AT_MOST))
        v.layout(0,0,v.measuredWidth,v.measuredHeight)
        val bitmap=Bitmap.createBitmap(v.width,v.height,Bitmap.Config.ARGB_8888)
        val c=Canvas(bitmap)
        c.drawColor(Color.rgb(145,145,145)); v.draw(c)
        File(outDir(),"$name.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
    }
    private fun settings(p: Ui.Palette, tag: String) {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val a = controller.get()
        val running = KimiState.running
        try {
            KimiState.running = true
            MainActivity::class.java.getDeclaredField("palette").apply { isAccessible = true }.set(a, p)
            MainActivity::class.java.getDeclaredField("webScheme").apply { isAccessible = true }
                .set(a, if (p == Ui.DARK) "dark" else "light")
            MainActivity::class.java.getDeclaredMethod("showSettingsDialog").apply { isAccessible = true }.invoke(a)
            fun capture(page: String) {
                snap("$tag-$page")
                val scroll = views(latest().window!!.decorView).filterIsInstance<ScrollView>().first()
                if (scroll.canScrollVertically(1)) {
                    if (tag == "narrow" && page == "settings") {
                        scroll.scrollTo(0, (scroll.getChildAt(0).height - scroll.height) / 2)
                        snap("$tag-$page-middle")
                    }
                    scroll.scrollTo(0, scroll.getChildAt(0).height)
                    snap("$tag-$page-bottom")
                }
            }
            capture("settings")
            click("高级设置")
            capture("advanced")
            for (title in listOf("重启引擎", "发送使用遥测", "环境迁移与备份", "导出文件", "OAuth 续期护栏")) {
                val layout = labels().first { it.text.toString() == title }.layout
                assertTrue(title, (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 })
            }
        } finally {
            latest()?.dismiss()
            KimiState.running = running
            controller.destroy()
        }
    }
    fun show(p:Ui.Palette,tag:String) {
        settings(p, tag)
        val a=Robolectric.buildActivity(MainActivity::class.java).get()
        MainActivity::class.java.getDeclaredField("palette").apply{isAccessible=true}.set(a,p)
        fun manager() {MainActivity::class.java.getDeclaredMethod("showStagingManager").apply{isAccessible=true}.invoke(a);idle()}
        manager();snap("$tag-empty");latest().dismiss()
        fun file(name:String,text:String)=File(StagingArea.dir(a),name).apply { writeText(text);setLastModified(1797910200000L) }
        val body=file("分享正文.txt","—————  2026-12-22  —————\n\n小周  09:15\n\n周末徒步的路线定了吗？\n\n阿林  09:18\n\n定了，沿溪谷往北走。记得带水和防风衣。\n\n小周  09:20\n\n[文件: 路线图.pdf]")
        val pdf=file("路线图.pdf","demo")
        val title="周末徒步群的聊天记录"
        StagingGroups.record(a,"g",listOf(body,pdf),body,title,true)
        file("行前准备清单.txt","items".repeat(50))
        val txt=file("分享正文 (1).txt","春季露营清单")
        StagingGroups.record(a,"f",listOf(txt),txt,"露营装备清单")
        manager();snap("$tag-manager")
        click(title)
        for(i in 1..100){idle();if(labels().any{it.text.contains("小周")}) break;Thread.sleep(10)}
        assertTrue(labels().any{it.text.contains("小周")});snap("$tag-chat")
        click(pdf.name);snap("$tag-file");latest().dismiss()
        var calls=0
        val chooser=CameraFileChooser(a,p){calls++}
        chooser.show(object:FileChooserParams(){
            override fun getMode()=MODE_OPEN_MULTIPLE
            override fun getAcceptTypes()=arrayOf("*/*")
            override fun isCaptureEnabled()=false
            override fun getTitle():CharSequence?=null
            override fun getFilenameHint():String?=null
            override fun createIntent()=Intent()
        })
        idle();snap("$tag-entry");click("文件中转站");snap("$tag-picker")
        val box=labels().filterIsInstance<CheckBox>().first { it.contentDescription?.contains(title)==true }
        box.performClick();idle();snap("$tag-selected")
        assertTrue(labels().any{it.text.contains("1 个 ZIP") && it.visibility==View.VISIBLE});assertTrue(labels().any{it.contentDescription?.contains("上传 1 个 ZIP")==true && it.isClickable && it.isEnabled})
        click(title);snap("$tag-choice")
        latest().cancel();idle();assertEquals(0,calls)
        latest().cancel();idle();assertEquals(1,calls)
    }
    @Test fun light(){show(Ui.LIGHT,"light")}
    @Test fun dark(){show(Ui.DARK,"dark")}
    @Test @Config(qualifiers="zh-rCN-w320dp-h640dp-xhdpi") fun narrow(){ val res=org.robolectric.RuntimeEnvironment.getApplication().resources; res.updateConfiguration(android.content.res.Configuration(res.configuration).apply{fontScale=1.3f},res.displayMetrics);show(Ui.LIGHT,"narrow") }
    @Test fun zipAndPartial(){
        val a=Robolectric.buildActivity(MainActivity::class.java).get()
        fun file(name:String)=File(StagingArea.dir(a),name).apply {writeText("小周  09:18\n\n明天见")}
        val txt=file("分享正文.txt")
        val pdf=file("路线图.pdf")
        val title="测试聊天记录"
        StagingGroups.record(a,"g",listOf(txt,pdf),txt,title,true)
        var result:Array<android.net.Uri>?=null
        var calls=0
        val chooser=CameraFileChooser(a,Ui.LIGHT){result=it;calls++}
        chooser.show(object:FileChooserParams(){
            override fun getMode()=MODE_OPEN_MULTIPLE
            override fun getAcceptTypes()=arrayOf("*/*")
            override fun isCaptureEnabled()=false
            override fun getTitle():CharSequence?=null
            override fun getFilenameHint():String?=null
            override fun createIntent()=Intent()
        })
        idle();click("文件中转站");click(title);click(pdf.name)
        latest().cancel();idle();snap("partial")
        val box=labels().filterIsInstance<CheckBox>().single()
        assertFalse(box.isChecked);box.performClick();idle()
        val upload=labels().first{it.isClickable && it.isEnabled && it.text.startsWith("上传")}
        upload.performClick()
        for(i in 1..200){idle();if(calls>0)break;Thread.sleep(10)}
        assertEquals(1,calls)
        assertEquals("application/zip",a.contentResolver.getType(result!!.single()))
    }
    @Test fun galleryAndPagination() {
        val a=Robolectric.buildActivity(MainActivity::class.java).get()
        val body=File(StagingArea.dir(a),"分享正文.txt").apply{
            writeText("小林  08:54\n\n[图片: 山.png]\n\n"+(1..15).joinToString("\n\n"){"小周  09:15\n\n消息第${it}条"})
        }
        fun image(name:String)=File(StagingArea.dir(a),name).apply{
            val b=Bitmap.createBitmap(180,100,Bitmap.Config.ARGB_8888)
            val c=Canvas(b)
            c.drawColor(Color.rgb(219,236,246))
            c.drawCircle(120f,30f,14f,Paint().apply{color=Color.rgb(254,186,94)})
            c.drawPath(Path().apply{moveTo(0f,100f);lineTo(62f,24f);lineTo(140f,100f);close()},Paint().apply{color=Color.rgb(75,126,115)})
            c.drawPath(Path().apply{moveTo(42f,100f);lineTo(128f,54f);lineTo(180f,100f);close()},Paint().apply{color=Color.rgb(35,78,75)})
            outputStream().use{b.compress(Bitmap.CompressFormat.PNG,100,it)}
        }
        val files=listOf(body,image("山.png"),image("山峰.png"))
        StagingGroups.record(a,"g",files,body,"徒步聊天记录",true)
        val group=StagingGroups.list(a,files).single()
        val s=Ui.Sheet(a,Ui.LIGHT,group.title)
        StagingViews.detail(s,group,files){s.add(TextView(a).apply{text=it.name})}
        s.show()
        fun photo()=views(s.body).find{it.contentDescription?.contains("查看大图，山.png")==true}
        for(i in 1..100){idle();if(photo()!=null)break;Thread.sleep(10)}
        snap("pictures");for(i in 1..100){idle();if(photo()?.isClickable==true)break;Thread.sleep(10)}
        assertTrue(photo()!!.isClickable);snap("pictures")
        assertTrue(views(s.body).any{it.contentDescription?.contains("查看大图，山峰.png")==true})
        photo()!!.performClick();idle()
        assertNotSame(s.dialog,latest());latest().dismiss();idle()
        val more=views(s.body).filterIsInstance<TextView>().first{it.text.contains("更多")||it.text.contains("展开")}
        more.performClick();idle();assertTrue(views(s.body).filterIsInstance<TextView>().any{it.text.contains("消息第15条")})
    }
    private fun picker(mode:Int, accepts:String):FileChooserParams=object:FileChooserParams(){
        override fun getMode()=mode
        override fun getAcceptTypes()=arrayOf(accepts)
        override fun isCaptureEnabled()=false
        override fun getTitle():CharSequence?=null
        override fun getFilenameHint():String?=null
        override fun createIntent()=Intent()
    }
    @Test fun unsupportedZipAndSingle(){
        val a=Robolectric.buildActivity(MainActivity::class.java).get()
        fun file(s:String)=File(StagingArea.dir(a),s).apply{writeText("记录")}
        val body=file("分享正文.txt")
        val extra=file("徒步计划.txt")
        val title="徒步聊天记录"
        StagingGroups.record(a,"x",listOf(body,extra),body,title,true)
        var calls=0
        val chooser=CameraFileChooser(a,Ui.LIGHT){calls++}
        chooser.show(picker(FileChooserParams.MODE_OPEN_MULTIPLE,".txt"))
        idle();click("文件中转站")
        assertTrue(labels().filterIsInstance<CheckBox>().isEmpty())
        click(title);click(extra.name);click(body.name)
        assertFalse(labels().single{it.text=="上传"}.isEnabled)
        snap("unsupported")
        click(extra.name);assertTrue(labels().single{it.text=="上传"}.isEnabled)
        latest().cancel();idle();latest().cancel();idle();assertEquals(1,calls)
        var result:Array<android.net.Uri>?=null
        CameraFileChooser(a,Ui.LIGHT){result=it;calls++}.show(picker(FileChooserParams.MODE_OPEN,".txt"))
        idle();click("文件中转站");click(title);click(extra.name)
        assertEquals(2,calls);assertEquals(StagingArea.uriFor(a,extra),result!!.single())
    }
    @Test fun receiveProgressAndCancel(){
        val i=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,"演示")
        val a=Robolectric.buildActivity(ShareReceiveActivity::class.java,i).create().get()
        val d=latest()
        val v=d.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val w=v.resources.displayMetrics.widthPixels
        v.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1500,View.MeasureSpec.AT_MOST))
        v.layout(0,0,w,v.measuredHeight)
        val bmp=Bitmap.createBitmap(w,v.height,Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        File(outDir(),"receive.png").outputStream().use{bmp.compress(Bitmap.CompressFormat.PNG,100,it)}
        assertTrue(views(v).filterIsInstance<ProgressBar>().isNotEmpty())
        d.cancel();idle();assertTrue(a.isFinishing)
    }
    @Test fun failedFiles(){
        val a=Robolectric.buildActivity(ShareReceiveActivity::class.java).get()
        ShareReceiveActivity::class.java.getDeclaredField("palette").apply{isAccessible=true}.set(a,Ui.DARK)
        val errors=(1..10).map{StagingImportResult.Failure("行程图$it.jpg","无法读取文件")}
        ShareReceiveActivity::class.java.getDeclaredMethod("finishImport",List::class.java,List::class.java).apply{isAccessible=true}.invoke(a,listOf(File("example")),errors)
        idle()
        val all=labels().joinToString { it.text }
        assertTrue(all.contains("行程图8.jpg"));assertFalse(all.contains("行程图9.jpg"))
        latest().cancel();idle();assertTrue(a.isFinishing)
    }
    @Test fun ordinaryGroupDoesNotBecomeZip(){
        val a=Robolectric.buildActivity(MainActivity::class.java).get()
        fun file(s:String)=File(StagingArea.dir(a),s).apply{writeText("计划")}
        val chat=listOf(file("正文.txt"),file("附件.txt"))
        val plain=listOf(file("日程表.txt"),file("地点.txt"))
        StagingGroups.record(a,"a",chat,chat.first(),"微信聊天记录",true)
        StagingGroups.record(a,"b",plain,null,"普通分享",false)
        var result:Array<android.net.Uri>?=null
        var calls=0
        CameraFileChooser(a,Ui.DARK){result=it;calls++}.show(picker(FileChooserParams.MODE_OPEN_MULTIPLE,"*/*"))
        idle();click("文件中转站")
        val boxes=labels().filterIsInstance<CheckBox>()
        assertEquals(2,boxes.size)
        boxes.forEach{it.performClick()};idle()
        assertTrue(labels().any{it.text.contains("1 个 ZIP 和 2 个文件")})
        snap("mixed")
        click("上传")
        for(i in 1..200){idle();if(calls>0)break;Thread.sleep(10)}
        assertEquals(1,calls);assertEquals(3,result!!.size)
        assertTrue(result!!.toList().containsAll(plain.map{StagingArea.uriFor(a,it)!!}))
        assertEquals(1,result!!.count{a.contentResolver.getType(it)=="application/zip"})
    }
}
