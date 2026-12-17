package net.ankio.ledger.summary

// Modification for Vu's fork (GPL-3.0-only, same license as upstream
// AldenHe/huayoupu-ledger): post one notification at ~22:00 every
// day summarizing today's posted bills, so an assistant with notification
// access can read the day's spending from the notification shade.
// No network access is added; everything stays on-device.

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import net.ankio.ledger.R
import net.ankio.ledger.core.Direction
import net.ankio.ledger.core.Money
import net.ankio.ledger.core.PaymentApps
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.ledger
import net.ankio.ledger.ui.MainActivity
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

object DailySummary {
    private const val CHANNEL = "daily_summary_v3"
    private const val NOTIFICATION_ID = 4722
    private const val REQUEST_CODE = 4722
    private const val HOUR = 22
    private const val MAX_LINES = 30
    private const val MAX_CHARS = 3500
    private const val PREFS = "daily_summary"
    private const val KEY_LAST_POSTED = "last_posted_date"

    /** Schedule the next 22:00 summary. Safe to call repeatedly. */
    fun schedule(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val trigger = nextTriggerMillis()
        val intent = pendingIntent(context)
        // Exact alarms survive Doze and aggressive OEM background limits
        // (e.g. ColorOS) far better than inexact ones; fall back when the
        // exact-alarm permission has not been granted.
        val exactAllowed = android.os.Build.VERSION.SDK_INT < 31 ||
            alarm.canScheduleExactAlarms()
        if (exactAllowed) {
            runCatching {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, intent)
            }.onFailure {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, intent)
            }
        } else {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, intent)
        }
    }

    /** Manual trigger from the in-app button: post today's summary now. */
    fun postNow(context: Context) {
        val appContext = context.applicationContext
        thread { runCatching { postToday(appContext) } }
        schedule(appContext)
    }

    internal fun nextTriggerMillis(now: Long = System.currentTimeMillis()): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, HOUR)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQUEST_CODE,
            Intent(context, DailySummaryReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** Query today's posted records and post the summary notification. */
    fun postToday(context: Context) {
        val dayStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val start = dayStart.timeInMillis
        val end = start + 24L * 60 * 60 * 1000
        val records = context.ledger.store.posted(start, end)
            .sortedBy { it.bill.occurredAt }
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(start))
        val (headline, body) = format(records)
        post(context, date, headline, body)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_POSTED, date).apply()
    }

    /** If the device was off at 22:00, catch up on boot / app start. */
    fun postIfMissed(context: Context) {
        val now = Calendar.getInstance()
        if (now.get(Calendar.HOUR_OF_DAY) < HOUR) return
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now.time)
        val last = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_POSTED, null)
        if (last != today) thread { runCatching { postToday(context) } }
    }

    internal fun format(records: List<LedgerRecord>): Pair<String, String> {
        val expenses = records.filter { it.bill.direction == Direction.EXPENSE }
        val incomes = records.filter { it.bill.direction == Direction.INCOME }
        val expenseCents = expenses.sumOf { it.bill.amountCents ?: 0L }
        val incomeCents = incomes.sumOf { it.bill.amountCents ?: 0L }
        if (records.isEmpty()) return "今日无支出" to "今日无支出 · 0笔"
        val headline = "总支出 ¥${Money.display(expenseCents)} · ${expenses.size}笔" +
            " | 总收入 ¥${Money.display(incomeCents)} · ${incomes.size}笔"
        val time = SimpleDateFormat("HH:mm", Locale.US)
        val lines = records.map { record ->
            val bill = record.bill
            val sign = if (bill.direction == Direction.INCOME) "+" else "-"
            val amount = bill.amountCents?.let { Money.display(it) } ?: "?"
            val merchant = bill.merchant.ifBlank { "未知商户" }
                .replace(Regex("\\s+"), " ").take(24)
            "${time.format(Date(bill.occurredAt))} $sign$amount $merchant ${channel(record)}"
        }
        val shown = lines.take(MAX_LINES)
        var body = (listOf(headline) + shown).joinToString("\n")
        if (lines.size > shown.size) body += "\n…其余${lines.size - shown.size}笔略"
        if (body.length > MAX_CHARS) body = body.take(MAX_CHARS) + "\n…明细过长已截断"
        return headline to body
    }

    private fun channel(record: LedgerRecord): String = when (record.capture.origin) {
        PaymentApps.WECHAT -> "微信"
        PaymentApps.ALIPAY -> "支付宝"
        PaymentApps.TAOBAO -> "淘宝"
        else -> "手动"
    }

    private fun post(context: Context, date: String, headline: String, body: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "每日账单汇总", NotificationManager.IMPORTANCE_DEFAULT)
                    .apply {
                        description = "每晚汇总当天账单"
                        setSound(null, null); enableVibration(false); setShowBadge(false)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
            )
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.huayoupu_notification_small)
            .setColor(context.getColor(R.color.huayoupu_coral))
            .setContentTitle("花有谱今日账单 $date")
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(
                PendingIntent.getActivity(
                    context, NOTIFICATION_ID, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            // NOT ongoing / NOT local-only / NOT status-category: Vu's
            // assistant reads the shade via a notification listener, and
            // ongoing status notifications (e.g. VPN) never showed up in
            // its feed even though they were visible on the phone (v7).
            // A plain dismissible reminder notification matches the
            // notifications that do get through. autoCancel stays false
            // so tapping it does not remove it before it is read.
            .setOngoing(false)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setLocalOnly(false)
            .setShowWhen(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }
}

/** Fired by AlarmManager at ~22:00 daily. */
class DailySummaryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        thread {
            try {
                runCatching { DailySummary.postToday(context) }
            } finally {
                DailySummary.schedule(context)
                pending.finish()
            }
        }
    }
}

/** Re-arm the daily alarm after reboot or app update. */
class DailySummaryBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        DailySummary.schedule(context)
        DailySummary.postIfMissed(context)
    }
}
