package dev.bubbleclaw

import android.content.Context
import android.content.SharedPreferences

/**
 * Single source of truth for persisted configuration.
 * Defaults match the contract: a local OpenClaw gateway, no control mode.
 */
object AppPrefs {
    private const val FILE = "bubbleclaw"
    const val BUBBLE_SIZE_MIN_DP = 32
    const val BUBBLE_SIZE_MAX_DP = 72
    const val BUBBLE_SIZE_DEFAULT_DP = 48
    const val DEFAULT_BACKEND_MODEL = "hyperqwen/qwen4-35b-a3b-qengine"

    // Voice mode defaults: local Speaches server on the LAN, no auth.
    const val DEFAULT_SPEACHES_URL = "http://192.168.1.59:18030"
    const val DEFAULT_STT_MODEL = "istupakov/parakeet-tdt-0.6b-v3-onnx"
    const val DEFAULT_STT_LANGUAGE = "fr"
    const val DEFAULT_TTS_MODEL = "speaches-ai/piper-fr_FR-upmc-medium"
    const val DEFAULT_TTS_VOICE = "upmc"

    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        if (!::prefs.isInitialized) {
            prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        }
    }

    /** Test hook: binds the store to an in-memory implementation (JVM unit tests). */
    internal fun initForTest(store: SharedPreferences) {
        prefs = store
    }

    var baseUrl: String
        get() = prefs.getString("baseUrl", "")!!
        set(value) = prefs.edit().putString("baseUrl", value.trim()).apply()

    var token: String
        get() = prefs.getString("token", "")!!
        set(value) = prefs.edit().putString("token", value.trim()).apply()

    var model: String
        get() = prefs.getString("model", "openclaw/boss")!!
        set(value) = prefs.edit().putString("model", value.trim()).apply()

    var backendModel: String
        get() = prefs.getString("backendModel", DEFAULT_BACKEND_MODEL)
            .orEmpty()
            .ifBlank { DEFAULT_BACKEND_MODEL }
        set(value) = prefs.edit()
            .putString("backendModel", value.trim().ifBlank { DEFAULT_BACKEND_MODEL })
            .apply()

    var sessionId: String
        get() = prefs.getString("sessionId", "android:bubbleclaw")!!
        set(value) = prefs.edit().putString("sessionId", value.trim()).apply()

    /** Off by default since 0.23: the chat opens instantly, capture is one tap away. */
    var autoScreenshot: Boolean
        get() = prefs.getBoolean("autoScreenshot", false)
        set(value) = prefs.edit().putBoolean("autoScreenshot", value).apply()

    var includeVisibleText: Boolean
        get() = prefs.getBoolean("includeVisibleText", false)
        set(value) = prefs.edit().putBoolean("includeVisibleText", value).apply()

    var controlMode: Boolean
        get() = prefs.getBoolean("controlMode", false)
        set(value) = prefs.edit().putBoolean("controlMode", value).apply()

    var bubbleEnabled: Boolean
        get() = prefs.getBoolean("bubbleEnabled", true)
        set(value) = prefs.edit().putBoolean("bubbleEnabled", value).apply()

    var streamEnabled: Boolean
        get() = prefs.getBoolean("streamEnabled", true)
        set(value) = prefs.edit().putBoolean("streamEnabled", value).apply()

    var crashReportsEnabled: Boolean
        get() = prefs.getBoolean("crashReportsEnabled", true)
        set(value) = prefs.edit().putBoolean("crashReportsEnabled", value).apply()

    var bubbleSkin: BubbleSkin
        get() = BubbleSkin.fromName(prefs.getString("bubbleSkin", BubbleSkin.Lobster.name))
        set(value) = prefs.edit().putString("bubbleSkin", value.name).apply()

    var bubbleSizeDp: Int
        get() = prefs.getInt("bubbleSizeDp", BUBBLE_SIZE_DEFAULT_DP)
            .coerceIn(BUBBLE_SIZE_MIN_DP, BUBBLE_SIZE_MAX_DP)
        set(value) = prefs.edit()
            .putInt("bubbleSizeDp", value.coerceIn(BUBBLE_SIZE_MIN_DP, BUBBLE_SIZE_MAX_DP))
            .apply()

    var bubbleY: Int
        get() = prefs.getInt("bubbleY", -1)
        set(value) = prefs.edit().putInt("bubbleY", value).apply()

    var bubbleOnLeft: Boolean
        get() = prefs.getBoolean("bubbleOnLeft", false)
        set(value) = prefs.edit().putBoolean("bubbleOnLeft", value).apply()

    var onboardingDone: Boolean
        get() = prefs.getBoolean("onboardingDone", false)
        set(value) = prefs.edit().putBoolean("onboardingDone", value).apply()

    var sendScreenshot: Boolean
        get() = prefs.getBoolean("sendScreenshot", false)
        set(value) = prefs.edit().putBoolean("sendScreenshot", value).apply()

    var activeConversationId: String
        get() = prefs.getString("activeConversationId", "")!!
        set(value) = prefs.edit().putString("activeConversationId", value).apply()

    var speachesUrl: String
        get() = stringOrDefault("speachesUrl", DEFAULT_SPEACHES_URL)
        set(value) = prefs.edit().putString("speachesUrl", value.trim()).apply()

    var sttModel: String
        get() = stringOrDefault("sttModel", DEFAULT_STT_MODEL)
        set(value) = prefs.edit().putString("sttModel", value.trim()).apply()

    var sttLanguage: String
        get() = stringOrDefault("sttLanguage", DEFAULT_STT_LANGUAGE)
        set(value) = prefs.edit().putString("sttLanguage", value.trim()).apply()

    var ttsModel: String
        get() = stringOrDefault("ttsModel", DEFAULT_TTS_MODEL)
        set(value) = prefs.edit().putString("ttsModel", value.trim()).apply()

    var ttsVoice: String
        get() = stringOrDefault("ttsVoice", DEFAULT_TTS_VOICE)
        set(value) = prefs.edit().putString("ttsVoice", value.trim()).apply()

    /** Speak answers aloud; when off the voice screen only shows the text. */
    var ttsEnabled: Boolean
        get() = prefs.getBoolean("ttsEnabled", true)
        set(value) = prefs.edit().putBoolean("ttsEnabled", value).apply()

    /** Hands-free loop: listen again automatically once the answer has been spoken. */
    var voiceAutoListen: Boolean
        get() = prefs.getBoolean("voiceAutoListen", true)
        set(value) = prefs.edit().putBoolean("voiceAutoListen", value).apply()

    /** Dictation in the chat sends the transcript right away (normal, long answer). */
    var dictationAutoSend: Boolean
        get() = prefs.getBoolean("dictationAutoSend", true)
        set(value) = prefs.edit().putBoolean("dictationAutoSend", value).apply()

    /** Spoken answer length, see [VoiceMode.Length]. */
    var voiceAnswerLength: VoiceMode.Length
        get() = VoiceMode.Length.fromKey(prefs.getString("voiceAnswerLength", null))
        set(value) = prefs.edit().putString("voiceAnswerLength", value.key).apply()

    /** Silence that ends listening (voice mode and dictation), 0 = only stop on tap. */
    var voiceEndSilenceMs: Int
        get() = prefs.getInt("voiceEndSilenceMs", SilenceDetector.DEFAULT_END_SILENCE_MS)
        set(value) = prefs.edit().putInt("voiceEndSilenceMs", value).apply()

    /** See [SessionPolicy]: 0 = every opening, -1 = never, otherwise idle minutes. */
    var newSessionAfterMinutes: Int
        get() = prefs.getInt("newSessionAfterMinutes", SessionPolicy.DEFAULT_MINUTES)
        set(value) = prefs.edit().putInt("newSessionAfterMinutes", value).apply()

    /** Blank values fall back to the default so a cleared field never breaks requests. */
    private fun stringOrDefault(key: String, default: String): String =
        prefs.getString(key, default).orEmpty().trim().ifBlank { default }
}
