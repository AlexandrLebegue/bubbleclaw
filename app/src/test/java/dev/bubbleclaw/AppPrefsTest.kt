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
}
