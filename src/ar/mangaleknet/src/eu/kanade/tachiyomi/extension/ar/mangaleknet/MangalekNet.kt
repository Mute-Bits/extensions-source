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
import okhttp3.FormBody
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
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
            .addInterceptor(FixDoubleEncodedGenreSlugInterceptor())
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

    /**
     * Fixes MadaraBase double-encoding Arabic genre slugs:
     * MadaraBase extracts encodedPath (%d8%a7...) and Madara.kt passes it to FormBody.Builder.add(),
     * which re-encodes '%' as '%25'. WordPress then looks up '%25d8...' and returns 0 results.
     * Decoding any percent-encoded term values inside admin-ajax.php FormBody fixes single-genre,
     * multi-genre (AND/OR), query+genre, status+genre, and related-manga queries.
     */
    private class FixDoubleEncodedGenreSlugInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            if (request.method != "POST" || !request.url.encodedPath.endsWith("/admin-ajax.php")) {
                return chain.proceed(request)
            }
            val body = request.body ?: return chain.proceed(request)
            val fixedBody = when {
                body is FormBody -> {
                    var changed = false
                    val builder = FormBody.Builder()
                    for (i in 0 until body.size) {
                        val name = body.name(i)
                        val value = body.value(i)
                        val newValue = if (name.contains("[terms]") && PERCENT_ENCODED_REGEX.containsMatchIn(value)) {
                            changed = true
                            try {
                                URLDecoder.decode(value, "UTF-8")
                            } catch (_: Exception) {
                                value
                            }
                        } else {
                            value
                        }
                        builder.add(name, newValue)
                    }
                    if (changed) builder.build() else null
                }
                else -> {
                    val buf = Buffer()
                    body.writeTo(buf)
                    val raw = buf.readUtf8()
                    if (raw.contains("%25", ignoreCase = true) && raw.contains("terms")) {
                        val fixed = raw.replace(Regex("%25([0-9a-fA-F]{2})"), "%")
                        fixed.toResponseBody(body.contentType()).let {
                            okhttp3.RequestBody.create(body.contentType(), fixed)
                        }
                    } else {
                        null
                    }
                }
            }
            return if (fixedBody != null) {
                chain.proceed(request.newBuilder().post(fixedBody).build())
            } else {
                chain.proceed(request)
            }
        }

        private companion object {
            val PERCENT_ENCODED_REGEX = Regex("%[0-9a-fA-F]{2}")
        }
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
