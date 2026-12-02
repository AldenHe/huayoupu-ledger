package net.ankio.ledger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import net.ankio.ledger.LedgerApp
import net.ankio.ledger.capture.CaptureProcessor
import net.ankio.ledger.core.*
import net.ankio.ledger.ocr.OcrClient
import net.ankio.ledger.ocr.RecognitionBackend
import net.ankio.ledger.ocr.RecognitionResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AutomaticCategoryTest {
    private val app get() = ApplicationProvider.getApplicationContext<LedgerApp>()

    @Test fun defaultCategoryOnlyReplacesExpenseFallbackAndNeverChangesReview() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "automatic-category-${UUID.randomUUID()}.db"
        try {
            LedgerStore(context, dbName).use { store ->
                val now = System.currentTimeMillis()
                val capture = Capture(Source.OCR, PaymentApps.WECHAT, "合成支付记录", now)
                fun bill(category: String, amount: Long, review: Boolean = false) = ParsedBill(
                    amount, Direction.EXPENSE, "合成商户-$amount", category, now, "SYNTHETIC-$amount", !review,
                    if (review) "待核对" else "", true)
                fun save(value: ParsedBill, defaultCategory: String? = "居住") =
                    (store.ingest(capture, value, defaultCategory = defaultCategory) as IngestResult.Saved).record

                assertEquals("居住", save(bill("其他", 1200)).bill.category)
                assertEquals("餐饮", save(bill("餐饮", 1300)).bill.category)
                val review = save(bill("其他", 1400, review = true))
                assertEquals(RecordState.REVIEW, review.state)
                assertEquals("其他", review.bill.category)
                val posted = save(bill("其他", 1400))
                assertEquals(review.id, posted.id)
                assertEquals(RecordState.POSTED, posted.state)
                assertEquals("居住", posted.bill.category)
                assertEquals("其他", save(bill("其他", 1500), defaultCategory = null).bill.category)
                val deleted = "已删除分类"
                assertTrue(store.addCategory(CustomCategory(deleted, Direction.EXPENSE)))
                store.deleteCategory(CustomCategory(deleted, Direction.EXPENSE))
                assertEquals("其他", save(bill("其他", 1600), defaultCategory = deleted).bill.category)
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test fun deniedPermissionCancelsBeforeSavingRecognition() = runBlocking {
        val bill = bill()
        val task = app.tasks.create(Source.OCR, "payment_auto:${PaymentApps.WECHAT}")
        var permitted = true
        val client = OcrClient(app, RecognitionBackend { _, _, stillAllowed, _, _, _ ->
            assertTrue(stillAllowed())
            // 模拟识别结束前权限失效，即便已有可入账的结果也必须丢弃。
            permitted = false
            RecognitionResult("合成识别结果", bill)
        })
        try {
            try {
                CaptureProcessor(app, client).processPrepared(byteArrayOf(1), Source.OCR, PaymentApps.WECHAT, task) { permitted }
                fail("应在权限失效后取消识别")
            } catch (_: CancellationException) {
                assertEquals("CANCELLED", app.tasks.status(task))
                assertFalse(app.store.all().any { it.bill.merchant == bill.merchant })
            }
        } finally {
            app.store.all().filter { it.bill.merchant == bill.merchant }.forEach { app.store.delete(it.id) }
            app.tasks.delete(task)
        }
    }

    @Test fun automaticOcrTaskUsesItsPaymentAppsDefaultCategory() = runBlocking {
        val oldCategory = app.channels.defaultCategory(PaymentApps.WECHAT)
        val bill = bill()
        val task = app.tasks.create(Source.OCR, "payment_auto:${PaymentApps.WECHAT}")
        val client = OcrClient(app, RecognitionBackend { _, _, _, _, _, _ ->
            RecognitionResult("支付成功 合成自动分类账单", bill)
        })
        try {
            app.channels.setDefaultCategory(PaymentApps.WECHAT, "居住")
            assertTrue(app.tasks.automatic(task))
            val result = CaptureProcessor(app, client)
                .processPrepared(byteArrayOf(1), Source.OCR, PaymentApps.WECHAT, task) { true } as IngestResult.Saved
            assertEquals("SUCCEEDED", app.tasks.status(task))
            assertEquals("居住", app.store.get(result.record.id)?.bill?.category)
        } finally {
            app.store.all().filter { it.bill.merchant == bill.merchant }.forEach { app.store.delete(it.id) }
            app.tasks.delete(task)
            app.channels.setDefaultCategory(PaymentApps.WECHAT, oldCategory)
            app.changed()
        }
    }

    private fun bill() = ParsedBill(1200, Direction.EXPENSE, "合成自动分类商户-${UUID.randomUUID()}", "其他",
        System.currentTimeMillis(), "SYNTHETIC-${UUID.randomUUID()}", true, "", true)
}
