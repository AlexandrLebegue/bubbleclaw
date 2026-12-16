package dev.bubbleclaw

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.UUID

/**
 * Client for a local Speaches server (OpenAI-compatible audio API) built on
 * HttpURLConnection and org.json. Blocking calls: always invoke from a worker thread.
 * [cancel] aborts the in-flight call from any thread; the client stays reusable.
 */
class SpeachesClient(
    baseUrl: String,
    private val sttModel: String,
    private val language: String,
    private val ttsModel: String,
    private val voice: String
) {
    private val root = baseUrl.trim().trimEnd('/')
    private val apiRoot = if (root.endsWith("/v1")) root else "$root/v1"

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    companion object {
        const val UNREACHABLE =
            "Service vocal injoignable. Vérifie l'URL Speaches dans Réglages › Voix et le réseau local."
        const val TIMEOUT = "Le service vocal ne répond pas à temps. Réessaie."
        const val INVALID_URL =
            "URL Speaches invalide. Utilise une adresse complète commençant par http:// ou https://."

        fun validateBaseUrl(baseUrl: String): String? {
            val value = baseUrl.trim()
            if (value.isEmpty()) return "URL Speaches vide. Renseigne l'adresse du service vocal."
            val uri = runCatching { URI(value) }.getOrNull() ?: return INVALID_URL
            if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) {
                return INVALID_URL
            }
            return null
        }

        fun fromPrefs(): SpeachesClient = SpeachesClient(
            AppPrefs.speachesUrl,
            AppPrefs.sttModel,
            AppPrefs.sttLanguage,
            AppPrefs.ttsModel,
            AppPrefs.ttsVoice
        )

        /** JSON body for /v1/audio/speech. */
        fun speechPayload(model: String, voice: String, input: String): JSONObject = JSONObject()
            .put("model", model)
            .put("voice", voice)
            .put("input", input)
            .put("response_format", "wav")
    }

    fun cancel() {
        runCatching { activeConnection?.disconnect() }
    }

    /** Uploads a WAV recording and returns the transcript (possibly empty). */
    fun transcribe(audio: File): String {
        val boundary = "----bubbleclaw" + UUID.randomUUID().toString().replace("-", "")
        val connection = open("$apiRoot/audio/transcriptions", readTimeoutMs = 45_000)
        try {
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.setRequestProperty("Accept", "application/json")
            // A 30 s 16 kHz mono recording is about 1 MB: build the body in memory and send
            // it with a fixed length, which every server accepts (no chunked upload).
            val body = multipartBody(boundary, audio)
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            if (code !in 200..299) throw ApiException(httpError("Transcription", code, connection))
            val response = connection.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(response).optString("text", "").trim()
        } catch (e: ApiException) {
            throw e
        } catch (e: Exception) {
            throw ApiException(networkMessage(e))
        } finally {
            release(connection)
        }
    }

    /** Synthesizes [text] to a WAV file inside [directory]. */
    fun speak(text: String, directory: File): File {
        val connection = open("$apiRoot/audio/speech", readTimeoutMs = 20_000)
        val target = File(directory, "tts-${System.nanoTime()}.wav")
        try {
            val bytes = speechPayload(ttsModel, voice, text).toString().toByteArray(Charsets.UTF_8)
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "audio/wav")
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            if (code !in 200..299) throw ApiException(httpError("Synthèse vocale", code, connection))
            directory.mkdirs()
            connection.inputStream.use { input -> target.outputStream().use { input.copyTo(it, 16 * 1024) } }
            if (target.length() <= WavFormat.HEADER_SIZE) throw ApiException("Synthèse vocale vide.")
            return target
        } catch (e: ApiException) {
            target.delete()
            throw e
        } catch (e: Exception) {
            target.delete()
            throw ApiException(networkMessage(e))
        } finally {
            release(connection)
        }
    }

    private fun multipartBody(boundary: String, audio: File): ByteArray {
        val out = ByteArrayOutputStream(audio.length().toInt() + 1024)
        fun line(value: String) = out.write(value.toByteArray(Charsets.UTF_8))
        fun field(name: String, value: String) {
            line("--$boundary\r\n")
            line("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
            line(value)
            line("\r\n")
        }
        field("model", sttModel)
        if (language.isNotBlank()) field("language", language)
        field("response_format", "json")
        line("--$boundary\r\n")
        line("Content-Disposition: form-data; name=\"file\"; filename=\"${audio.name}\"\r\n")
        line("Content-Type: audio/wav\r\n\r\n")
        audio.inputStream().use { it.copyTo(out, 16 * 1024) }
        line("\r\n--$boundary--\r\n")
        return out.toByteArray()
    }

    private fun open(url: String, readTimeoutMs: Int): HttpURLConnection {
        validateBaseUrl(root)?.let { throw ApiException(it) }
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 5_000
        connection.readTimeout = readTimeoutMs
        connection.doInput = true
        connection.doOutput = true
        connection.useCaches = false
        activeConnection = connection
        return connection
    }

    private fun release(connection: HttpURLConnection) {
        if (activeConnection === connection) activeConnection = null
        runCatching { connection.disconnect() }
    }

    private fun httpError(what: String, code: Int, connection: HttpURLConnection): String {
        val body = runCatching { connection.errorStream?.bufferedReader()?.use { it.readText() } }
            .getOrNull()?.trim()?.take(160).orEmpty()
        return if (body.isEmpty()) "$what : erreur HTTP $code." else "$what : erreur HTTP $code ($body)."
    }

    private fun networkMessage(e: Exception): String = when (e) {
        is SocketTimeoutException -> TIMEOUT
        is UnknownHostException, is ConnectException, is IOException -> UNREACHABLE
        else -> e.message?.let { "Erreur du service vocal : $it" } ?: UNREACHABLE
    }
}
