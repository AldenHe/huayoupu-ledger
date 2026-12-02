package net.ankio.ledger.ui

import android.content.Intent
import android.net.Uri
import android.os.Build

/** 导出的入口不能依赖系统分享面板过滤，显式 Intent 也必须核对动作、类型和 URI。 */
internal fun shareUris(intent: Intent): List<Uri> {
    if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return emptyList()
    if (intent.type?.startsWith("image/") != true || intent.type == "image/") return emptyList()
    return try {
        val streams: List<*> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.streamExtra())
            else -> intent.streamExtras()
        }
        // 错误类型不能强转，否则恶意 extras 会在读取列表元素时使入口崩溃。
        if (streams.any { it !is Uri }) return emptyList()
        val uris = if (streams.isNotEmpty()) streams.filterIsInstance<Uri>() else {
            val clip = intent.clipData ?: return emptyList()
            (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        }
        uris.filter { it.scheme == "content" && !it.authority.isNullOrBlank() }.distinct()
    } catch (_: RuntimeException) {
        // 分享方可能传入无法反序列化的 Parcelable，按无有效图片处理。
        emptyList()
    }
}

private fun Intent.streamExtra(): android.os.Parcelable? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    else @Suppress("DEPRECATION") getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM)

private fun Intent.streamExtras(): List<*> =
    if (Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
    else @Suppress("DEPRECATION") getParcelableArrayListExtra<android.os.Parcelable>(Intent.EXTRA_STREAM).orEmpty()
