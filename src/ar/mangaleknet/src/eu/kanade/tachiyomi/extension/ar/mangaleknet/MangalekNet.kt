package eu.kanade.tachiyomi.extension.ar.mangaleknet

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.multisrc.madara.Madara
import eu.kanade.tachiyomi.source.ConfigurableSource
import keiyoushi.annotation.Source
import keiyoushi.network.answerWebShield
import keiyoushi.utils.getPreferences
import keiyoushi.utils.tryParseDate
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayOutputStream
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class MangalekNet : Madara(), ConfigurableSource {

    override val filterNonMangaItems get() = false

    override val chapterMode = ChapterMode.MangaAjax

    private val preferences by lazy { getPreferences() }

    override val chapterDateFormat = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.forLanguageTag("ar"))
    private val isoDateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)

    override fun parseChapterDate(date: String?) = super.parseChapterDate(date).takeIf {
        it != 0L
    } ?: isoDateFormat.tryParseDate(date)

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder =
        answerWebShield(intl["webshield_error"]) { client }
            .addInterceptor(ImageCompressionInterceptor { getCompressionQuality() })

    private fun getCompressionQuality(): Int =
        preferences.getString(PREF_IMAGE_QUALITY, "80")?.toIntOrNull() ?: 80

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_IMAGE_QUALITY
            title = "Image Download Compression"
            entries = arrayOf(
                "Original (no re-compression — largest files)",
                "Balanced (80% WebP/JPEG — recommended)",
                "Compact (65% WebP/JPEG — smallest)",
            )
            entryValues = arrayOf("0", "80", "65")
            setDefaultValue("80")
            summary = "%s"
        }.also(screen::addPreference)
    }

    private class ImageCompressionInterceptor(
        private val qualityProvider: () -> Int,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val response = chain.proceed(chain.request())
            val quality = qualityProvider()
            if (quality <= 0 || !response.isSuccessful) return response

            val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
            if (!contentType.startsWith("image/")) return response

            val originalBytes = response.body.bytes()
            if (originalBytes.size < 250_000) {
                return response.newBuilder()
                    .body(originalBytes.toResponseBody(response.body.contentType()))
                    .build()
            }

            val compressed = try {
                val bitmap = BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size)
                    ?: return response.newBuilder()
                        .body(originalBytes.toResponseBody(response.body.contentType()))
                        .build()
                try {
                    val out = ByteArrayOutputStream()
                    val (format, mime) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY to "image/webp"
                    } else {
                        Bitmap.CompressFormat.JPEG to "image/jpeg"
                    }
                    bitmap.compress(format, quality, out)
                    val newBytes = out.toByteArray()
                    if (newBytes.size < originalBytes.size) newBytes to mime else null
                } finally {
                    bitmap.recycle()
                }
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Exception) {
                null
            }

            return if (compressed != null) {
                val (newBytes, mime) = compressed
                response.newBuilder()
                    .header("Content-Type", mime)
                    .header("Content-Length", newBytes.size.toString())
                    .body(newBytes.toResponseBody(mime.toMediaType()))
                    .build()
            } else {
                response.newBuilder()
                    .body(originalBytes.toResponseBody(response.body.contentType()))
                    .build()
            }
        }
    }

    companion object {
        private const val PREF_IMAGE_QUALITY = "mangaleknet_image_quality"
    }
}
