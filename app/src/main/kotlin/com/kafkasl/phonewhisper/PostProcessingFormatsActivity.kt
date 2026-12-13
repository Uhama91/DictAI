package com.kafkasl.phonewhisper

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.radiobutton.MaterialRadioButton

class PostProcessingFormatsActivity : AppCompatActivity() {
    private val palette: ThemePalette
        get() = ThemeTokens.palette(this)

    private lateinit var formatsStore: PostProcessingFormats
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: FormatsAdapter

    private val syncObserver: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            reloadFormats()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        formatsStore = PostProcessingFormats(this)

        val padH = dp(20)
        val padTop = dp(14)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(LP_MATCH, LP_MATCH)
            background = NotebookBackgroundDrawable(this@PostProcessingFormatsActivity)
            setPadding(padH, padTop, padH, 0)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(padH + bars.left, padTop + bars.top, padH + bars.right, bars.bottom)
            insets
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP)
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
            layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f)
        }
        val addButton = MaterialButton(this).apply {
            text = "Nouveau format"
            isAllCaps = false
            minHeight = dp(44)
            backgroundTintList = ColorStateList.valueOf(palette.green)
            setTextColor(palette.onGreen)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener { showFormatEditorDialog(existing = null) }
        }
        topBar.addView(backButton)
        topBar.addView(addButton)
        root.addView(topBar)

        root.addView(TextView(this).apply {
            text = "Modes de mise en forme"
            textSize = 34f
            setTextColor(palette.ink)
            ResourcesCompat.getFont(this@PostProcessingFormatsActivity, R.font.caveat)?.let { typeface = it }
            setPadding(0, dp(4), 0, dp(2))
        })

        root.addView(TextView(this).apply {
            text = "Le mode actif s’applique à la correction locale (LFM3 1.7B) et cloud (OpenRouter)."
            textSize = 14f
            setTextColor(palette.inkMuted)
            setPadding(0, 0, 0, dp(12))
        })

        adapter = FormatsAdapter(
            onSelect = { format ->
                formatsStore.select(format)
                PreferenceSyncCoordinator.get(this).requestSync()
                reloadFormats()
            },
            onEdit = { format -> showFormatEditorDialog(existing = format) },
            onDelete = { format ->
                formatsStore.delete(format.id)
                PreferenceSyncCoordinator.get(this).requestSync()
                reloadFormats()
            },
        )
        recycler = RecyclerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, 0, 1f)
            layoutManager = LinearLayoutManager(this@PostProcessingFormatsActivity)
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(32))
            adapter = this@PostProcessingFormatsActivity.adapter
        }
        root.addView(recycler)

        setContentView(root)
        reloadFormats()
    }

    override fun onStart() {
        super.onStart()
        PreferenceSyncCoordinator.get(this).observeData(syncObserver)
        reloadFormats()
    }

    override fun onStop() {
        PreferenceSyncCoordinator.get(this).unobserveData(syncObserver)
        super.onStop()
    }

    private fun reloadFormats() {
        val all = formatsStore.all()
        val selectedId = formatsStore.selected().id
        adapter.submit(all, selectedId)
    }

    private fun showFormatEditorDialog(existing: PostProcessingFormat?) {
        val nameField = styledInput("Nom du format (ex. Compte rendu)").apply {
            isSingleLine = true
            maxLines = 1
            existing?.let { setText(it.name) }
        }
        val instructionsField = styledInput("Instructions (ex. Organiser en 3 points clairs…)").apply {
            isSingleLine = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
            existing?.let { setText(it.instructions) }
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(nameField, LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                bottomMargin = dp(10)
            })
            addView(instructionsField, LinearLayout.LayoutParams(LP_MATCH, LP_WRAP))
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Nouveau format" else "Modifier le format")
            .setView(container)
            .setPositiveButton("Enregistrer") { _, _ ->
                val name = nameField.text.toString().trim()
                val instructions = instructionsField.text.toString().trim()
                if (name.isBlank() || name.length > 60 || instructions.isBlank() || instructions.length > 4000) {
                    toast("Saisissez un nom (≤ 60) et des instructions")
                    return@setPositiveButton
                }
                formatsStore.save(existing?.id, name, instructions)
                PreferenceSyncCoordinator.get(this).requestSync()
                reloadFormats()
            }
            .setNegativeButton("Annuler", null)
        if (existing != null) {
            builder.setNeutralButton("Supprimer") { _, _ ->
                formatsStore.delete(existing.id)
                PreferenceSyncCoordinator.get(this).requestSync()
                reloadFormats()
            }
        }
        builder.show()
    }

    private fun styledInput(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        textSize = 15f
        minHeight = dp(48)
        setTextColor(palette.ink)
        setHintTextColor(palette.inkMuted)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(palette.surface)
            setStroke(dp(1), palette.stroke)
        }
    }

    private fun formatSummary(format: PostProcessingFormat): String = when (format.id) {
        "cleanup" -> "Ponctuation, orthographe et hésitations, sans restructurer"
        "corrected" -> "Correction globale et structuration en paragraphes par idée"
        "list" -> "Organisation en liste à puces • sans inventer d’élément"
        "email" -> "E-mail structuré avec salutation et formule si dictées"
        else -> format.instructions
    }

    private fun dp(value: Int) = ThemeTokens.dp(this, value)
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private inner class FormatsAdapter(
        private val onSelect: (PostProcessingFormat) -> Unit,
        private val onEdit: (PostProcessingFormat) -> Unit,
        private val onDelete: (PostProcessingFormat) -> Unit,
    ) : RecyclerView.Adapter<FormatsAdapter.FormatViewHolder>() {

        private var items: List<PostProcessingFormat> = emptyList()
        private var selectedId: String = PostProcessingFormats.builtins.first().id
        private val builtinIds = PostProcessingFormats.builtins.map { it.id }.toSet()

        fun submit(next: List<PostProcessingFormat>, activeId: String) {
            items = next
            selectedId = activeId
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FormatViewHolder {
            val colors = palette
            val card = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(colors.surface)
                setStroke(dp(1), colors.stroke)
            }
            val rowBg = RippleDrawable(
                ColorStateList.valueOf((colors.green and 0x00FFFFFF) or 0x33000000),
                card,
                null,
            )
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(10), dp(8), dp(10))
                background = rowBg
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(LP_MATCH, LP_WRAP).apply {
                    bottomMargin = dp(8)
                }
            }
            val radio = MaterialRadioButton(parent.context).apply {
                isClickable = false
                isFocusable = false
                buttonTintList = ColorStateList.valueOf(colors.green)
            }
            val textCol = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
            }
            val title = TextView(parent.context).apply {
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(colors.ink)
            }
            val subtitle = TextView(parent.context).apply {
                textSize = 13f
                setTextColor(colors.inkMuted)
                maxLines = 2
                setPadding(0, dp(2), 0, 0)
            }
            textCol.addView(title)
            textCol.addView(subtitle)

            val edit = TextView(parent.context).apply {
                text = "✎"
                textSize = 17f
                setTextColor(colors.green)
                gravity = Gravity.CENTER
                minWidth = dp(40)
                minHeight = dp(44)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(44))
            }
            val delete = TextView(parent.context).apply {
                text = "✕"
                textSize = 16f
                setTextColor(colors.inkMuted)
                gravity = Gravity.CENTER
                minWidth = dp(40)
                minHeight = dp(44)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(44))
            }

            row.addView(radio)
            row.addView(textCol)
            row.addView(edit)
            row.addView(delete)
            return FormatViewHolder(row, radio, title, subtitle, edit, delete)
        }

        override fun onBindViewHolder(holder: FormatViewHolder, position: Int) {
            val format = items[position]
            val isCustom = format.id !in builtinIds
            holder.radio.isChecked = format.id == selectedId
            holder.title.text = format.name
            holder.subtitle.text = formatSummary(format)
            holder.row.setOnClickListener { onSelect(format) }
            holder.edit.visibility = if (isCustom) View.VISIBLE else View.GONE
            holder.delete.visibility = if (isCustom) View.VISIBLE else View.GONE
            holder.edit.contentDescription = "Modifier ${format.name}"
            holder.delete.contentDescription = "Supprimer ${format.name}"
            holder.edit.setOnClickListener { onEdit(format) }
            holder.delete.setOnClickListener { onDelete(format) }
        }

        override fun getItemCount(): Int = items.size

        private inner class FormatViewHolder(
            val row: LinearLayout,
            val radio: MaterialRadioButton,
            val title: TextView,
            val subtitle: TextView,
            val edit: TextView,
            val delete: TextView,
        ) : RecyclerView.ViewHolder(row)
    }

    companion object {
        private const val LP_MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val LP_WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
