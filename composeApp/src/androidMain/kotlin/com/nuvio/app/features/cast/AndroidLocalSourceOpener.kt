package com.nuvio.app.features.cast

import android.content.Context
import android.net.Uri

/** Downloads saved to a folder the user picked are content:// addresses; plain files go through [FileSourceOpener]. */
internal class AndroidLocalSourceOpener(context: Context) : LocalSourceOpener {
    private val resolver = context.applicationContext.contentResolver

    override fun open(url: String): LocalSource? {
        if (!url.startsWith("content:", ignoreCase = true)) return FileSourceOpener.open(url)
        val uri = Uri.parse(url)
        val length: Long = runCatching {
            val descriptor = resolver.openAssetFileDescriptor(uri, "r") ?: return null
            try {
                if (descriptor.length >= 0) descriptor.length else descriptor.parcelFileDescriptor.statSize
            } finally {
                descriptor.close()
            }
        }.getOrNull()?.takeIf { it > 0L } ?: return null
        val type = runCatching { resolver.getType(uri) }.getOrNull()
        return LocalSource(length, CastMediaSupport.mimeFromContentType(type)) { offset ->
            val descriptor = resolver.openAssetFileDescriptor(uri, "r") ?: throw java.io.FileNotFoundException(url)
            // The stream owns the descriptor and closes it with itself; skip() seeks within the file.
            descriptor.createInputStream().also { stream ->
                var left = offset
                while (left > 0) {
                    val skipped = stream.skip(left)
                    if (skipped <= 0) break
                    left -= skipped
                }
            }
        }
    }
}
