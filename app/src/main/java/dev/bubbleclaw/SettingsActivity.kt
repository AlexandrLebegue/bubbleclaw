package dev.bubbleclaw

import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial

class SettingsActivity : AppCompatActivity() {

    private lateinit var bubbleButton: MaterialButton
    private lateinit var testResult: TextView
    private lateinit var testButton: MaterialButton

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = findViewById<ScrollView>(R.id.settings_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        findViewById<TextView>(R.id.back_button).setOnClickListener { finish() }

        val baseUrl = findViewById<EditText>(R.id.base_url)
        val token = findViewById<EditText>(R.id.token)
        val model = findViewById<EditText>(R.id.model)
        val backendModel = findViewById<EditText>(R.id.backend_model)
        val session = findViewById<EditText>(R.id.session)

        baseUrl.setText(AppPrefs.baseUrl)
        token.setText(AppPrefs.token)
        model.setText(AppPrefs.model)
        backendModel.setText(AppPrefs.backendModel)
        session.setText(AppPrefs.sessionId)

        baseUrl.doAfterTextChanged { AppPrefs.baseUrl = it?.toString().orEmpty() }
        token.doAfterTextChanged { AppPrefs.token = it?.toString().orEmpty() }
        model.doAfterTextChanged { AppPrefs.model = it?.toString().orEmpty() }
        backendModel.doAfterTextChanged { AppPrefs.backendModel = it?.toString().orEmpty() }
        session.doAfterTextChanged { AppPrefs.sessionId = it?.toString().orEmpty() }

        val autoScreenshot = findViewById<SwitchMaterial>(R.id.switch_auto_screenshot)
        val visibleText = findViewById<SwitchMaterial>(R.id.switch_visible_text)
        val control = findViewById<SwitchMaterial>(R.id.switch_control)
        val stream = findViewById<SwitchMaterial>(R.id.switch_stream)
        val crashReports = findViewById<SwitchMaterial>(R.id.switch_crash_reports)

        autoScreenshot.isChecked = AppPrefs.autoScreenshot
        visibleText.isChecked = AppPrefs.includeVisibleText
        control.isChecked = AppPrefs.controlMode
        stream.isChecked = AppPrefs.streamEnabled
        crashReports.isChecked = AppPrefs.crashReportsEnabled

        autoScreenshot.setOnCheckedChangeListener { _, checked -> AppPrefs.autoScreenshot = checked }
        visibleText.setOnCheckedChangeListener { _, checked -> AppPrefs.includeVisibleText = checked }
        control.setOnCheckedChangeListener { _, checked ->
            AppPrefs.controlMode = checked
            if (checked && !Permissions.accessibilityEnabled(this)) {
                Toast.makeText(
                    this,
                    "Mode contrôle enregistré, mais le service d'accessibilité est coupé : active-le pour agir sur l'écran.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        stream.setOnCheckedChangeListener { _, checked -> AppPrefs.streamEnabled = checked }
        crashReports.setOnCheckedChangeListener { _, checked -> AppPrefs.crashReportsEnabled = checked }

        val bubbleSize = findViewById<Slider>(R.id.bubble_size_slider)
        val bubbleSizeValue = findViewById<TextView>(R.id.bubble_size_value)
        bubbleSize.valueFrom = AppPrefs.BUBBLE_SIZE_MIN_DP.toFloat()
        bubbleSize.valueTo = AppPrefs.BUBBLE_SIZE_MAX_DP.toFloat()
        bubbleSize.stepSize = 4f
        val initialSize = AppPrefs.BUBBLE_SIZE_MIN_DP +
            ((AppPrefs.bubbleSizeDp - AppPrefs.BUBBLE_SIZE_MIN_DP) / 4) * 4
        bubbleSize.value = initialSize.toFloat()
        bubbleSizeValue.text = getString(R.string.settings_bubble_size_value, initialSize)
        bubbleSize.addOnChangeListener { _, value, fromUser ->
            if (!fromUser) return@addOnChangeListener
            val size = value.toInt().coerceIn(AppPrefs.BUBBLE_SIZE_MIN_DP, AppPrefs.BUBBLE_SIZE_MAX_DP)
            AppPrefs.bubbleSizeDp = size
            bubbleSizeValue.text = getString(R.string.settings_bubble_size_value, size)
            BubbleService.refreshBubbleSize()
        }
        renderSkinPicker()
        renderSessionChoices()

        bindVoiceSettings()
        renderVoiceChoices()

        testResult = findViewById(R.id.test_result)
        testButton = findViewById(R.id.test_button)
        testButton.setOnClickListener { testConnection() }

        bubbleButton = findViewById(R.id.bubble_button)
        bubbleButton.setOnClickListener { toggleBubble() }

        findViewById<MaterialButton>(R.id.diagnostic_button).setOnClickListener {
            startActivity(android.content.Intent(this, DiagnosticActivity::class.java))
        }

        findViewById<MaterialButton>(R.id.clear_chat_button).apply {
            setText(R.string.chat_clear_all)
            setOnClickListener {
                androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                    .setMessage(getString(R.string.chat_clear_all_confirm))
                    .setNegativeButton(getString(R.string.chat_clear_no), null)
                    .setPositiveButton(getString(R.string.chat_clear_yes)) { _, _ ->
                        ChatViewModel.get(this@SettingsActivity).clearAllConversations()
                        Toast.makeText(
                            this@SettingsActivity,
                            getString(R.string.chat_cleared),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    .show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Permissions.buildChecklist(this, findViewById(R.id.permissions_container))
        updateBubbleButton()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == Permissions.REQUEST_NOTIFICATIONS) {
            if (grantResults.isNotEmpty() && grantResults[0] != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(
                    this,
                    "Notifications refusées : Android peut masquer l'état de la bulle.",
                    Toast.LENGTH_LONG
                ).show()
            }
            Permissions.buildChecklist(this, findViewById(R.id.permissions_container))
        }
    }

    private fun testConnection() {
        ApiClient.validateBaseUrl(AppPrefs.baseUrl)?.let { error ->
            testResult.setTextColor(ContextCompat.getColor(this, R.color.danger))
            testResult.text = error
            return
        }
        testButton.isEnabled = false
        testResult.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        testResult.text = getString(R.string.settings_testing)
        Thread {
            var message: String
            var ok: Boolean
            try {
                val models = ApiClient.fromPrefs().listModels()
                ok = true
                message = if (models.isEmpty()) {
                    "Gateway joignable, aucun modèle listé."
                } else {
                    "Gateway joignable. Modèles : ${models.joinToString(", ")}"
                }
            } catch (e: ApiException) {
                ok = false
                message = e.message ?: ApiClient.UNREACHABLE
            } catch (e: Exception) {
                ok = false
                message = e.message ?: ApiClient.UNREACHABLE
            }
            Diag.log(if (ok) "gateway test ok" else "gateway test failed")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                testResult.text = message
                testResult.setTextColor(
                    ContextCompat.getColor(this, if (ok) R.color.success else R.color.danger)
                )
                testButton.isEnabled = true
            }
        }.start()
    }

    private fun bindVoiceSettings() {
        val speachesUrl = findViewById<EditText>(R.id.speaches_url)
        val sttModel = findViewById<EditText>(R.id.stt_model)
        val sttLanguage = findViewById<EditText>(R.id.stt_language)
        val ttsModel = findViewById<EditText>(R.id.tts_model)
        val ttsVoice = findViewById<EditText>(R.id.tts_voice)
        speachesUrl.setText(AppPrefs.speachesUrl)
        sttModel.setText(AppPrefs.sttModel)
        sttLanguage.setText(AppPrefs.sttLanguage)
        ttsModel.setText(AppPrefs.ttsModel)
        ttsVoice.setText(AppPrefs.ttsVoice)
        speachesUrl.doAfterTextChanged { AppPrefs.speachesUrl = it?.toString().orEmpty() }
        sttModel.doAfterTextChanged { AppPrefs.sttModel = it?.toString().orEmpty() }
        sttLanguage.doAfterTextChanged { AppPrefs.sttLanguage = it?.toString().orEmpty() }
        ttsModel.doAfterTextChanged { AppPrefs.ttsModel = it?.toString().orEmpty() }
        ttsVoice.doAfterTextChanged { AppPrefs.ttsVoice = it?.toString().orEmpty() }

        val ttsEnabled = findViewById<SwitchMaterial>(R.id.switch_tts_enabled)
        val voiceAuto = findViewById<SwitchMaterial>(R.id.switch_voice_auto)
        ttsEnabled.isChecked = AppPrefs.ttsEnabled
        voiceAuto.isChecked = AppPrefs.voiceAutoListen
        ttsEnabled.setOnCheckedChangeListener { _, checked -> AppPrefs.ttsEnabled = checked }
        val dictationAutoSend = findViewById<SwitchMaterial>(R.id.switch_dictation_auto_send)
        dictationAutoSend.isChecked = AppPrefs.dictationAutoSend
        dictationAutoSend.setOnCheckedChangeListener { _, checked -> AppPrefs.dictationAutoSend = checked }
        voiceAuto.setOnCheckedChangeListener { _, checked -> AppPrefs.voiceAutoListen = checked }

        val voiceButton = findViewById<MaterialButton>(R.id.voice_test_button)
        val voiceResult = findViewById<TextView>(R.id.voice_test_result)
        voiceButton.setOnClickListener { testVoice(voiceButton, voiceResult) }
    }

    /** Round trip: synthesize a sentence with Speaches, then transcribe it back. */
    private fun testVoice(button: MaterialButton, result: TextView) {
        SpeachesClient.validateBaseUrl(AppPrefs.speachesUrl)?.let { error ->
            result.setTextColor(ContextCompat.getColor(this, R.color.danger))
            result.text = error
            return
        }
        button.isEnabled = false
        result.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        result.text = getString(R.string.settings_voice_testing)
        val directory = java.io.File(cacheDir, "voice/test")
        Thread {
            var ok = false
            val message = try {
                val client = SpeachesClient.fromPrefs()
                val ttsStart = System.currentTimeMillis()
                val audio = client.speak("Bonjour, la voix de BubbleClaw fonctionne.", directory)
                val ttsMs = System.currentTimeMillis() - ttsStart
                val sttStart = System.currentTimeMillis()
                val text = try {
                    client.transcribe(audio)
                } finally {
                    audio.delete()
                }
                val sttMs = System.currentTimeMillis() - sttStart
                ok = true
                "Voix OK. Synthèse : $ttsMs ms, transcription : $sttMs ms.\nEntendu : « $text »"
            } catch (e: ApiException) {
                e.message ?: SpeachesClient.UNREACHABLE
            } catch (e: Exception) {
                SpeachesClient.UNREACHABLE
            }
            Diag.log(if (ok) "voice test ok" else "voice test failed")
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.text = message
                result.setTextColor(ContextCompat.getColor(this, if (ok) R.color.success else R.color.danger))
                button.isEnabled = true
            }
        }.start()
    }

    /** Chips: every opening / 5 / 10 / 30 min / never (see SessionPolicy). */
    private fun renderSessionChoices() {
        renderChoices(
            R.id.session_choices,
            SessionPolicy.CHOICES.map { choice ->
                choice to when (choice) {
                    SessionPolicy.EVERY_OPENING -> getString(R.string.settings_new_session_every)
                    SessionPolicy.NEVER -> getString(R.string.settings_new_session_never)
                    else -> getString(R.string.settings_new_session_minutes, choice)
                }
            },
            AppPrefs.newSessionAfterMinutes
        ) { AppPrefs.newSessionAfterMinutes = it }
    }

    private fun renderVoiceChoices() {
        renderChoices(
            R.id.voice_length_choices,
            listOf(
                VoiceMode.Length.Brief to getString(R.string.settings_voice_length_brief),
                VoiceMode.Length.Normal to getString(R.string.settings_voice_length_normal),
                VoiceMode.Length.Detailed to getString(R.string.settings_voice_length_detailed)
            ),
            AppPrefs.voiceAnswerLength
        ) { AppPrefs.voiceAnswerLength = it }
        renderChoices(
            R.id.voice_silence_choices,
            SilenceDetector.END_SILENCE_CHOICES.map { ms ->
                ms to if (ms <= 0) {
                    getString(R.string.settings_voice_end_silence_manual)
                } else {
                    getString(R.string.settings_voice_end_silence_seconds, formatSeconds(ms))
                }
            },
            AppPrefs.voiceEndSilenceMs
        ) { AppPrefs.voiceEndSilenceMs = it }
    }

    private fun formatSeconds(ms: Int): String =
        if (ms % 1000 == 0) (ms / 1000).toString() else String.format(java.util.Locale.FRANCE, "%.1f", ms / 1000f)

    /** Row of pill choices; the selected one is highlighted and tapping one saves it. */
    private fun <T> renderChoices(containerId: Int, choices: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
        val container = findViewById<LinearLayout>(containerId)
        container.removeAllViews()
        for ((choice, label) in choices) {
            val active = choice == selected
            container.addView(
                TextView(this).apply {
                    text = label
                    textSize = 13f
                    gravity = Gravity.CENTER
                    minHeight = dp(40)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    setBackgroundResource(
                        if (active) R.drawable.bg_composer_toggle_on else R.drawable.bg_composer_toggle_off
                    )
                    setTextColor(
                        ContextCompat.getColor(
                            this@SettingsActivity,
                            if (active) R.color.coral_light else R.color.text_secondary
                        )
                    )
                    isSelected = active
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(8) }
                    setOnClickListener {
                        onPick(choice)
                        renderChoices(containerId, choices, choice, onPick)
                    }
                }
            )
        }
    }

    private fun renderSkinPicker() {
        val container = findViewById<LinearLayout>(R.id.skin_picker)
        container.removeAllViews()
        val selected = AppPrefs.bubbleSkin
        for (skin in BubbleSkin.values()) {
            val active = skin == selected
            val column = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                isClickable = true
                isFocusable = true
                if (active) setBackgroundResource(R.drawable.bg_context_card)
            }
            column.addView(
                LobsterBubbleView(this).apply {
                    this.skin = skin
                    state = BubbleState.Idle
                    layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
                    contentDescription = getString(skin.labelRes)
                }
            )
            column.addView(
                TextView(this).apply {
                    text = getString(skin.labelRes)
                    textSize = 11f
                    gravity = Gravity.CENTER
                    setTextColor(
                        ContextCompat.getColor(
                            this@SettingsActivity,
                            if (active) R.color.coral_light else R.color.text_secondary
                        )
                    )
                    setPadding(0, dp(4), 0, 0)
                }
            )
            column.setOnClickListener {
                if (AppPrefs.bubbleSkin == skin) return@setOnClickListener
                AppPrefs.bubbleSkin = skin
                BubbleService.refreshBubbleSkin()
                renderSkinPicker()
            }
            container.addView(column)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun updateBubbleButton() {
        bubbleButton.setText(
            if (BubbleService.isRunning()) R.string.settings_bubble_stop else R.string.settings_bubble_start
        )
    }

    private fun toggleBubble() {
        if (BubbleService.isRunning()) {
            BubbleService.stop(this)
            AppPrefs.bubbleEnabled = false
            Toast.makeText(this, "Bulle arrêtée", Toast.LENGTH_SHORT).show()
            bubbleButton.postDelayed({ updateBubbleButton() }, 300)
            return
        }
        if (!Permissions.overlayEnabled(this)) {
            Toast.makeText(this, "Autorise l'affichage par-dessus les autres apps.", Toast.LENGTH_LONG).show()
            startActivity(
                android.content.Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        AppPrefs.bubbleEnabled = true
        if (!BubbleService.start(this)) {
            Toast.makeText(
                this,
                "Android a refusé le démarrage du service. Rouvre l'application et réessaie.",
                Toast.LENGTH_LONG
            ).show()
        }
        if (!Permissions.accessibilityEnabled(this)) {
            Toast.makeText(this, "Active aussi le service d'accessibilité.", Toast.LENGTH_LONG).show()
        }
        if (Build.VERSION.SDK_INT >= 33 && !Permissions.hasNotificationPermission(this)) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                Permissions.REQUEST_NOTIFICATIONS
            )
        }
        bubbleButton.postDelayed({ updateBubbleButton() }, 400)
    }
}
