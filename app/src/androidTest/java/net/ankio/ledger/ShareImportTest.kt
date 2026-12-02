package net.ankio.ledger

import android.graphics.Bitmap
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import net.ankio.ledger.capture.ImageImporter
import net.ankio.ledger.capture.ImageImportState
import net.ankio.ledger.core.RecordState
import net.ankio.ledger.data.IngestResult
import net.ankio.ledger.ocr.OcrClient
import net.ankio.ledger.ocr.SyntheticRecognitionBackend
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** 全部图片与识别结果现场合成，不依赖真实账单、模型或网络。 */
@RunWith(AndroidJUnit4::class)
class ShareImportTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.ledger

    private fun response():JSONObject {
        val time=LocalDateTime.now().minusMinutes(2).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        // 故意没有交易号，日期与金额必须出现在原文中，才能覆盖可靠结果仍需确认。
        val bill=JSONObject().put("is_bill",true).put("amount","28.50").put("direction","expense")
            .put("merchant","合成分享商店").put("category","餐饮").put("occurred_at",time)
            .put("raw_text","支付成功 支付金额 28.50元 商户 合成分享商店 付款时间 $time").put("reliable",true)
        return JSONObject().put("choices",JSONArray().put(JSONObject().put("message",JSONObject().put("content",bill.toString()))))
    }

    private fun fixture():File {
        val file=File(app.cacheDir,"synthetic-share-${UUID.randomUUID()}.png")
        val bitmap=Bitmap.createBitmap(100,100,Bitmap.Config.ARGB_8888)
        try {
            // 每个用例使用不同像素，避免已有合成账单碰巧命中同一指纹。
            bitmap.eraseColor(0xff000000.toInt() or (UUID.randomUUID().hashCode() and 0x00ffffff))
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
        } finally { bitmap.recycle() }
        return file
    }

    private suspend fun finished(importer:ImageImporter):ImageImportState.Finished {
        val state=withTimeout(10_000) { importer.state.first { it is ImageImportState.Finished || it is ImageImportState.Failed } }
        assertTrue(state.toString(),state is ImageImportState.Finished)
        return state as ImageImportState.Finished
    }

    @Test fun reliableSharedImageRequiresConfirmationAndRepeatDoesNotCreateAnotherBill() = runBlocking {
        val before=app.store.all().map { it.uid }.toSet()
        val file=fixture()
        val reply=response()
        val importer=ImageImporter(app,OcrClient(app,SyntheticRecognitionBackend { _,_,_,_ -> reply }))
        val tasks=mutableListOf<Long>()
        try {
            tasks+=requireNotNull(importer.start(Uri.fromFile(file),requireReview=true))
            val saved=finished(importer).result as IngestResult.Saved
            assertTrue(saved.record.bill.reason,saved.record.bill.reliable)
            assertNull(saved.record.bill.transactionId)
            assertEquals(RecordState.REVIEW,saved.record.state)
            assertEquals("share",saved.record.capture.origin)
            assertNotNull(app.store.screenshot(saved.record.id))
            assertFalse(app.store.all().any { it.uid !in before && it.state==RecordState.POSTED })
            tasks+=requireNotNull(importer.start(Uri.fromFile(file),requireReview=true))
            val pendingRepeat=finished(importer)
            assertEquals(IngestResult.DuplicateSkipped,pendingRepeat.result)
            assertEquals(saved.record.id,pendingRepeat.sharedTaskId?.let(app.tasks::recordId))
            assertEquals(1,app.store.all().count { it.uid !in before })
            assertEquals(RecordState.REVIEW,app.store.get(saved.record.id)!!.state)
            app.store.saveEdited(app.store.get(saved.record.id)!!)
            assertEquals(RecordState.POSTED,app.store.get(saved.record.id)!!.state)
            tasks+=requireNotNull(importer.start(Uri.fromFile(file),requireReview=true))
            val postedRepeat=finished(importer)
            assertEquals(IngestResult.DuplicateSkipped,postedRepeat.result)
            assertEquals(saved.record.id,postedRepeat.sharedTaskId?.let(app.tasks::recordId))
            assertEquals(1,app.store.all().count { it.uid !in before })
            assertEquals(RecordState.POSTED,app.store.get(saved.record.id)!!.state)
        } finally {
            importer.cancel()
            app.store.all().filter { it.uid !in before }.forEach { app.store.delete(it.id) }
            tasks.forEach(app.tasks::delete)
            file.delete()
        }
    }

    @Test fun busyOrCancelledTaskCannotAcceptAnotherSharedResult() = runBlocking {
        val before=app.store.all().map { it.uid }.toSet()
        val file=fixture()
        val entered=CompletableDeferred<Unit>()
        val release=CompletableDeferred<Unit>()
        val importer=ImageImporter(app,OcrClient(app,SyntheticRecognitionBackend { _,_,_,_ ->
            entered.complete(Unit);release.await();response()
        }))
        var task:Long?=null
        try {
            task=requireNotNull(importer.start(Uri.fromFile(file),requireReview=true))
            withTimeout(10_000) { entered.await() }
            assertNull(importer.start(Uri.fromFile(file),requireReview=true))
            assertEquals(task,importer.activeTask)
            app.tasks.update(task,"CANCELLED","合成取消")
            release.complete(Unit)
            val cancelled=withTimeout(10_000) { importer.state.first { it is ImageImportState.Failed } }
            assertEquals("识别已停止，可以重新导入截图",(cancelled as ImageImportState.Failed).message)
            assertNull(importer.previewBytes)
            assertEquals(before,app.store.all().map { it.uid }.toSet())
        } finally {
            release.complete(Unit);importer.cancel();task?.let(app.tasks::delete);file.delete()
        }
    }
}
