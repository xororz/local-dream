package io.github.xororz.localdream.data

import android.content.Context
import java.io.File
import okhttp3.HttpUrl

/**
 * The user's Hugging Face access token, for models whose authors approve each download.
 *
 * It is kept out of backups and is only sent to huggingface.co itself, never to a mirror.
 */
object HuggingFaceToken {
    private const val HOST = "huggingface.co"

    private fun file(context: Context) = File(context.noBackupFilesDir, "hf_token")

    fun get(context: Context): String = runCatching { file(context).readText().trim() }.getOrDefault("")

    fun set(context: Context, token: String) {
        val file = file(context)
        runCatching { if (token.isBlank()) file.delete() else file.writeText(token.trim()) }
    }

    fun mayBeSentTo(url: HttpUrl): Boolean = url.isHttps && url.host == HOST
}
