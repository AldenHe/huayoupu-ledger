package net.ankio.ledger.ui

import android.content.Intent
import android.net.Uri

/** 导出的入口不能依赖系统分享面板过滤，显式 Intent 也必须核对动作、类型和 URI。 */
internal fun shareUris(intent: Intent): List<Uri> {
    if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return emptyList()
    if (intent.type?.startsWith("image/") != true || intent.type == "image/") return emptyList()
    return try {
        // 先读取原始值再判型，区分未提供 EXTRA_STREAM 与提供了错误类型。
        @Suppress("DEPRECATION")
        val stream = intent.extras?.get(Intent.EXTRA_STREAM)
        val uris = when {
            stream == null -> intent.clipData?.let { clip ->
                (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            }.orEmpty()
            intent.action == Intent.ACTION_SEND && stream is Uri -> listOf(stream)
            intent.action == Intent.ACTION_SEND_MULTIPLE && stream is ArrayList<*> && stream.all { it is Uri } ->
                stream.filterIsInstance<Uri>()
            else -> return emptyList()
        }
        uris.filter { it.scheme == "content" && !it.authority.isNullOrBlank() }.distinct()
    } catch (_: RuntimeException) {
        // 分享方可能传入无法反序列化的 Parcelable，按无有效图片处理。
        emptyList()
    }
}
