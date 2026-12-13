package com.kafkasl.phonewhisper

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlin.concurrent.thread

class LocalLlmSettingsActivity : AppCompatActivity() {
    private val palette: ThemePalette
        get() = ThemeTokens.palette(this)

    private lateinit var store: LfmModelStore
    private lateinit var statusView: TextView
    private lateinit var progressView: LinearProgressIndicator
    private lateinit var primaryButton: MaterialButton
    private lateinit var deleteButton: MaterialButton

    private var activeDownload = false
    private var cancellation: LfmDownloadCancellation? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = LfmModelStore(this)

        val padH = dp(20)
        val padTop = dp(14)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(LP_MATCH, LP_WRAP)
            background = NotebookBackgroundDrawable(this@LocalLlmSettingsActivity)
            setPadding(padH, padTop, padH, dp(24))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(padH + bars.left, padTop + bars.top, padH + bars.right, dp(24) + bars.bottom)
            insets
        }

        val backButton = TextView(this).apply {
            text = "‹ Retour"
            textSize = 17f
            setTextColor(palette.green)
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
            layoutParams = LinearLayout.LayoutParams(LP_WRAP, LP_WRAP)
        }
        root.addView(backButton)

        root.addView(TextView(this).apply {
            text = "Modèle local"
            textSize = 34f
            setTextColor(palette.ink)
            ResourcesCompat.getFont(this@LocalLlmSettingsActivity, R.font.caveat)?.let { typeface = it }
            setPadding(0, dp(4), 0, dp(4))
        })

        root.addView(TextView(this).apply {
            text = "La mise en forme locale s’exécute 100 % sur votre appareil, y compris sur les champs sensibles."
            textSize = 14f
            setTextColor(palette.inkMuted)
            setPadding(0, 0, 0, dp(16))
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(palette.surface)
                setStroke(dp(1), palette.stroke)
            }
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP)
        }

        card.addView(TextView(this).apply {
            text = LfmModelStore.MODEL_TITLE
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.ink)
        })

        card.addView(TextView(this).apply {
            text = "~0,70 Go (${LfmModelStore.formatBytes(LfmModelStore.EXPECTED_SIZE_BYTES)}) · 100 % hors-ligne"
            textSize = 14f
            setTextColor(palette.inkMuted)
            setPadding(0, dp(4), 0, dp(12))
        })

        statusView = TextView(this).apply {
            textSize = 15f
            setTextColor(palette.ink)
            setPadding(0, 0, 0, dp(10))
        }
        card.addView(statusView)

        progressView = LinearProgressIndicator(this).apply {
            visibility = View.GONE
            isIndeterminate = false
            max = 100
            setIndicatorColor(palette.green)
            trackColor = palette.raised
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, dp(4)).apply {
                bottomMargin = dp(14)
            }
        }
        card.addView(progressView)

        primaryButton = MaterialButton(this).apply {
            isAllCaps = false
            minHeight = dp(48)
            backgroundTintList = ColorStateList.valueOf(palette.green)
            setTextColor(palette.onGreen)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener { onPrimaryClick() }
        }
        card.addView(primaryButton)

        deleteButton = MaterialButton(this).apply {
            text = "Supprimer le modèle"
            isAllCaps = false
            minHeight = dp(48)
            backgroundTintList = ColorStateList.valueOf(palette.raised)
            setTextColor(palette.errorText)
            strokeColor = ColorStateList.valueOf(palette.stroke)
            strokeWidth = dp(1)
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP)
            setOnClickListener { onDeleteClick() }
        }
        card.addView(deleteButton)

        root.addView(card)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(palette.bg)
            isFillViewport = true
            addView(root)
        }
        setContentView(scroll)
        refreshIdleState()
    }

    override fun onResume() {
        super.onResume()
        if (!activeDownload) refreshIdleState()
    }

    override fun onDestroy() {
        cancellation?.cancel()
        cancellation = null
        super.onDestroy()
    }

    private fun onPrimaryClick() {
        if (activeDownload) {
            cancellation?.cancel()
            return
        }
        startDownload()
    }

    private fun onDeleteClick() {
        if (activeDownload) return
        LfmFormatEngine.unload()
        val deleted = store.deleteInstalled()
        if (deleted) {
            toast("Modèle local supprimé")
        } else {
            toast("Suppression impossible pour le moment")
        }
        refreshIdleState()
    }

    private fun startDownload() {
        activeDownload = true
        val token = LfmDownloadCancellation()
        cancellation = token
        progressView.visibility = View.VISIBLE
        progressView.isIndeterminate = false
        progressView.progress = 0
        primaryButton.text = "Mettre en pause"
        deleteButton.visibility = View.GONE
        statusView.text = "Préparation du téléchargement…"

        thread(name = "dictai-lfm-download") {
            store.download(token) { state ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    applyInstallState(state)
                }
            }
        }
    }

    private fun applyInstallState(state: LfmInstallState) {
        when (state) {
            is LfmInstallState.Downloading -> {
                val percent = ((100L * state.bytes) / state.total.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                progressView.visibility = View.VISIBLE
                progressView.isIndeterminate = false
                progressView.progress = percent
                statusView.setTextColor(palette.ink)
                statusView.text = "Téléchargement $percent % · ${LfmModelStore.formatBytes(state.bytes)} / ${LfmModelStore.formatBytes(state.total)}"
                primaryButton.visibility = View.VISIBLE
                primaryButton.text = "Mettre en pause"
                deleteButton.visibility = View.GONE
            }
            is LfmInstallState.Verifying -> {
                val percent = ((100L * state.bytes) / state.total.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                progressView.visibility = View.VISIBLE
                progressView.isIndeterminate = false
                progressView.progress = percent
                statusView.setTextColor(palette.ink)
                statusView.text = "Vérification SHA-256… $percent %"
                primaryButton.visibility = View.VISIBLE
                primaryButton.text = "Mettre en pause"
                deleteButton.visibility = View.GONE
            }
            is LfmInstallState.Installed -> {
                activeDownload = false
                cancellation = null
                refreshIdleState()
                toast("DictAI LFM2.5 1.2B installé")
            }
            LfmInstallState.Paused -> {
                activeDownload = false
                cancellation = null
                refreshIdleState()
            }
            is LfmInstallState.Error -> {
                activeDownload = false
                cancellation = null
                progressView.visibility = View.GONE
                statusView.setTextColor(palette.errorText)
                statusView.text = state.message
                primaryButton.visibility = View.VISIBLE
                primaryButton.text = if (store.partialSizeBytes() > 0L) "Reprendre" else "Télécharger"
                deleteButton.visibility = if (store.partialSizeBytes() > 0L) View.VISIBLE else View.GONE
            }
        }
    }

    private fun refreshIdleState() {
        val installed = store.installedModel() != null
        val partial = store.partialSizeBytes()
        progressView.visibility = View.GONE
        statusView.setTextColor(palette.ink)
        when {
            installed -> {
                statusView.text = "Installé · prêt hors-ligne"
                primaryButton.visibility = View.GONE
                deleteButton.visibility = View.VISIBLE
            }
            partial > 0L -> {
                statusView.text = "En pause · ${LfmModelStore.formatBytes(partial)} / ${LfmModelStore.formatBytes(LfmModelStore.EXPECTED_SIZE_BYTES)}"
                primaryButton.visibility = View.VISIBLE
                primaryButton.text = "Reprendre"
                deleteButton.visibility = View.VISIBLE
            }
            else -> {
                statusView.text = "Non installé"
                primaryButton.visibility = View.VISIBLE
                primaryButton.text = "Télécharger"
                deleteButton.visibility = View.GONE
            }
        }
    }

    private fun dp(value: Int) = ThemeTokens.dp(this, value)
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val LP_MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val LP_WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
