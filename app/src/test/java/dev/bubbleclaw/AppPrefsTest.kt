package dev.bubbleclaw

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class AppPrefsTest {

    private lateinit var store: FakeSharedPreferences

    @Before
    fun setUp() {
        store = FakeSharedPreferences()
        AppPrefs.initForTest(store)
    }

    @Test
    fun backendModelDefaultsToQwen4() {
        assertEquals("hyperqwen/qwen4-35b-a3b-qengine", AppPrefs.DEFAULT_BACKEND_MODEL)
        assertEquals(AppPrefs.DEFAULT_BACKEND_MODEL, AppPrefs.backendModel)
    }

    @Test
    fun savedBackendModelIsNeverOverwrittenByTheNewDefault() {
        store.values["backendModel"] = "hyperqwen/qwen3.8-27b"
        assertEquals("hyperqwen/qwen3.8-27b", AppPrefs.backendModel)
    }

    @Test
    fun blankBackendModelFallsBackToDefault() {
        AppPrefs.backendModel = "   "
        assertEquals(AppPrefs.DEFAULT_BACKEND_MODEL, AppPrefs.backendModel)
    }

    @Test
    fun voiceDefaultsPointToLocalSpeaches() {
        assertEquals("http://192.168.1.59:18030", AppPrefs.speachesUrl)
        assertEquals("istupakov/parakeet-tdt-0.6b-v3-onnx", AppPrefs.sttModel)
        assertEquals("fr", AppPrefs.sttLanguage)
        assertEquals("speaches-ai/piper-fr_FR-upmc-medium", AppPrefs.ttsModel)
        assertEquals("upmc", AppPrefs.ttsVoice)
        assertEquals(true, AppPrefs.ttsEnabled)
        assertEquals(true, AppPrefs.voiceAutoListen)
    }

    @Test
    fun savedSttModelIsNeverOverwrittenByTheNewDefault() {
        store.values["sttModel"] = "Systran/faster-whisper-base"
        assertEquals("Systran/faster-whisper-base", AppPrefs.sttModel)
        AppPrefs.sttModel = "Systran/faster-whisper-small"
        assertEquals("Systran/faster-whisper-small", AppPrefs.sttModel)
    }

    @Test
    fun voiceSettingsPersistAndBlankFallsBack() {
        AppPrefs.speachesUrl = "  http://10.0.0.2:8000  "
        AppPrefs.ttsEnabled = false
        AppPrefs.voiceAutoListen = false
        AppPrefs.sttModel = ""
        assertEquals("http://10.0.0.2:8000", AppPrefs.speachesUrl)
        assertEquals(false, AppPrefs.ttsEnabled)
        assertEquals(false, AppPrefs.voiceAutoListen)
        assertEquals(AppPrefs.DEFAULT_STT_MODEL, AppPrefs.sttModel)
    }

    @Test
    fun chatDefaultsForOnePointTwentyThree() {
        assertEquals(false, AppPrefs.autoScreenshot)
        assertEquals(true, AppPrefs.dictationAutoSend)
        assertEquals(SessionPolicy.DEFAULT_MINUTES, AppPrefs.newSessionAfterMinutes)
        store.values["autoScreenshot"] = true
        assertEquals(true, AppPrefs.autoScreenshot)
        AppPrefs.newSessionAfterMinutes = SessionPolicy.NEVER
        assertEquals(SessionPolicy.NEVER, AppPrefs.newSessionAfterMinutes)
    }

    @Test
    fun voiceLengthAndSilenceDefaultsAndPersistence() {
        assertEquals(VoiceMode.Length.Normal, AppPrefs.voiceAnswerLength)
        assertEquals(SilenceDetector.DEFAULT_END_SILENCE_MS, AppPrefs.voiceEndSilenceMs)
        AppPrefs.voiceAnswerLength = VoiceMode.Length.Detailed
        AppPrefs.voiceEndSilenceMs = 0
        assertEquals(VoiceMode.Length.Detailed, AppPrefs.voiceAnswerLength)
        assertEquals("detailed", store.values["voiceAnswerLength"])
        assertEquals(0, AppPrefs.voiceEndSilenceMs)
    }
}
