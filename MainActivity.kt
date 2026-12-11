package com.raceengineer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {
    private lateinit var key: EditText
    private lateinit var notes: EditText
    private lateinit var tickModel: EditText
    private lateinit var voiceModel: EditText
    private lateinit var tickSec: EditText
    private lateinit var gapSec: EditText
    private lateinit var voice: CheckBox
    private lateinit var listenSpeak: CheckBox
    private lateinit var logView: TextView

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { askProjection() }

    private val projLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            if (r.resultCode == RESULT_OK && r.data != null) {
                startForegroundService(
                    Intent(this, EngineerService::class.java)
                        .setAction(EngineerService.ACTION_START)
                        .putExtra(EngineerService.EXTRA_CODE, r.resultCode)
                        .putExtra(EngineerService.EXTRA_DATA, r.data)
                )
                moveTaskToBack(true)
            } else {
                toast("Screen capture permission denied")
            }
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun field(
        root: LinearLayout,
        label: String,
        value: String,
        input: Int = InputType.TYPE_CLASS_TEXT,
        lines: Int = 1
    ): EditText {
        root.addView(TextView(this).apply { text = label; setPadding(0, dp(12), 0, 0) })
        val e = EditText(this).apply {
            setText(value)
            inputType = input
            if (lines > 1) { minLines = lines; gravity = Gravity.TOP }
        }
        root.addView(e, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        return e
    }

    private fun normalizeModel(saved: String?, fallback: String): String {
        val v = saved?.trim().orEmpty()
        return if (v.isEmpty() || v.startsWith("claude-", ignoreCase = true)) fallback else v
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val p = getSharedPreferences(Cfg.FILE, Context.MODE_PRIVATE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(40), dp(16), dp(24))
        }
        root.addView(TextView(this).apply { text = "Race Engineer"; textSize = 24f })
        root.addView(TextView(this).apply {
            text = "Free Gemini API key: aistudio.google.com/apikey"
            textSize = 12f
            setPadding(0, dp(4), 0, dp(4))
        })

        key = field(
            root, "Gemini API key", p.getString(Cfg.KEY, "") ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        notes = field(
            root, "Session notes (driver, circuit, weather, setup, starting tyre, two-compound rule)",
            p.getString(Cfg.NOTES, "") ?: "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, 3
        )
        tickModel = field(root, "Routine model", normalizeModel(p.getString(Cfg.TICK_MODEL, null), Cfg.DEFAULT_TICK_MODEL))
        voiceModel = field(root, "Model when you speak", normalizeModel(p.getString(Cfg.VOICE_MODEL, null), Cfg.DEFAULT_VOICE_MODEL))
        tickSec = field(root, "Check every (seconds)", p.getString(Cfg.TICK_SEC, "8") ?: "8", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        gapSec = field(root, "Minimum quiet gap after speaking (seconds)", p.getString(Cfg.GAP_SEC, "6") ?: "6", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)

        voice = CheckBox(this).apply { text = "Listen to my voice"; isChecked = p.getBoolean(Cfg.VOICE, true) }
        listenSpeak = CheckBox(this).apply { text = "Listen while engineer speaks (headphones only)"; isChecked = p.getBoolean(Cfg.LISTEN_SPEAK, false) }
        root.addView(voice)
        root.addView(listenSpeak)

        root.addView(Button(this).apply { text = "Test API key"; setOnClickListener { testApiKey() } })
        root.addView(Button(this).apply { text = "Start engineer"; setOnClickListener { startEngineer() } })
        root.addView(Button(this).apply {
            text = "Stop"
            setOnClickListener {
                startService(Intent(this@MainActivity, EngineerService::class.java).setAction(EngineerService.ACTION_STOP))
            }
        })

        logView = TextView(this).apply { setPadding(0, dp(16), 0, 0); text = EngineerService.logText() }
        root.addView(logView)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        EngineerService.listener = { t -> runOnUiThread { logView.text = t } }
        logView.text = EngineerService.logText()
    }

    override fun onPause() {
        EngineerService.listener = null
        super.onPause()
    }

    private fun save() {
        getSharedPreferences(Cfg.FILE, Context.MODE_PRIVATE).edit()
            .putString(Cfg.KEY, key.text.toString().trim())
            .putString(Cfg.NOTES, notes.text.toString().trim())
            .putString(Cfg.TICK_MODEL, normalizeModel(tickModel.text.toString(), Cfg.DEFAULT_TICK_MODEL))
            .putString(Cfg.VOICE_MODEL, normalizeModel(voiceModel.text.toString(), Cfg.DEFAULT_VOICE_MODEL))
            .putString(Cfg.TICK_SEC, tickSec.text.toString().trim())
            .putString(Cfg.GAP_SEC, gapSec.text.toString().trim())
            .putBoolean(Cfg.VOICE, voice.isChecked)
            .putBoolean(Cfg.LISTEN_SPEAK, listenSpeak.isChecked)
            .apply()
    }

    private fun testApiKey() {
        save()
        val k = key.text.toString().trim()
        if (k.isBlank()) { toast("Enter your Gemini API key first"); return }
        val m = normalizeModel(tickModel.text.toString(), Cfg.DEFAULT_TICK_MODEL)
        EngineerService.log("Testing Gemini API key with $m...")
        Thread {
            try {
                val reply = GeminiClient(k).testKey(m)
                EngineerService.log("API key valid ($m): $reply")
                runOnUiThread { toast("Gemini API key works!") }
            } catch (e: Exception) {
                EngineerService.log("API key test failed: ${e.message}")
                runOnUiThread { toast("Key test failed: ${e.message}") }
            }
        }.start()
    }

    private fun startEngineer() {
        save()
        if (key.text.isBlank()) { toast("Enter your Gemini API key"); return }
        if (EngineerService.running) { toast("Already running"); return }
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        permLauncher.launch(perms.toTypedArray())
    }

    private fun askProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projLauncher.launch(mpm.createScreenCaptureIntent())
    }
}
