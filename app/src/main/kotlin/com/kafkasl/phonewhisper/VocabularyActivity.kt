package com.kafkasl.phonewhisper

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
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

class VocabularyActivity : AppCompatActivity() {
    private val palette: ThemePalette
        get() = ThemeTokens.palette(this)

    private lateinit var countView: TextView
    private lateinit var emptyView: TextView
    private lateinit var addField: EditText
    private lateinit var searchField: EditText
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: VocabularyAdapter

    private var allEntries: List<VocabularyEntry> = emptyList()
    private val syncObserver: () -> Unit = {
        if (!isFinishing && !isDestroyed) {
            reloadEntries()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val padH = dp(20)
        val padTop = dp(14)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(LP_MATCH, LP_MATCH)
            background = NotebookBackgroundDrawable(this@VocabularyActivity)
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
        val rawButton = MaterialButton(this).apply {
            text = "Texte brut"
            isAllCaps = false
            minHeight = dp(44)
            backgroundTintList = ColorStateList.valueOf(palette.raised)
            setTextColor(palette.ink)
            strokeColor = ColorStateList.valueOf(palette.stroke)
            strokeWidth = dp(1)
            setOnClickListener { showRawEditorDialog() }
        }
        topBar.addView(backButton)
        topBar.addView(rawButton)
        root.addView(topBar)

        root.addView(TextView(this).apply {
            text = "Mon vocabulaire"
            textSize = 34f
            setTextColor(palette.ink)
            ResourcesCompat.getFont(this@VocabularyActivity, R.font.caveat)?.let { typeface = it }
            setPadding(0, dp(4), 0, dp(2))
        })

        countView = TextView(this).apply {
            textSize = 14f
            setTextColor(palette.inkMuted)
            setPadding(0, 0, 0, dp(10))
        }
        root.addView(countView)

        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                bottomMargin = dp(8)
            }
        }
        addField = styledInput("Mot ou entendu => voulu").apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
            layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f).apply {
                marginEnd = dp(8)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    handleQuickAdd()
                    true
                } else {
                    false
                }
            }
        }
        val addButton = MaterialButton(this).apply {
            text = "Ajouter"
            isAllCaps = false
            minHeight = dp(48)
            backgroundTintList = ColorStateList.valueOf(palette.green)
            setTextColor(palette.onGreen)
            typeface = Typeface.DEFAULT_BOLD
            setOnClickListener { handleQuickAdd() }
        }
        addRow.addView(addField)
        addRow.addView(addButton)
        root.addView(addRow)

        searchField = styledInput("Rechercher…").apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                bottomMargin = dp(8)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    applyFilter()
                }
            })
        }
        root.addView(searchField)

        emptyView = TextView(this).apply {
            textSize = 15f
            setTextColor(palette.inkMuted)
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(20), dp(12), dp(12))
            visibility = View.GONE
        }
        root.addView(emptyView)

        adapter = VocabularyAdapter(
            onEdit = { entry -> showEditEntryDialog(entry) },
            onDelete = { entry -> removeEntry(entry) },
        )
        recycler = RecyclerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, 0, 1f)
            layoutManager = LinearLayoutManager(this@VocabularyActivity)
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(88))
            adapter = this@VocabularyActivity.adapter
        }
        root.addView(recycler)

        setContentView(root)
        reloadEntries()
    }

    override fun onStart() {
        super.onStart()
        PreferenceSyncCoordinator.get(this).observeData(syncObserver)
        reloadEntries()
    }

    override fun onStop() {
        PreferenceSyncCoordinator.get(this).unobserveData(syncObserver)
        super.onStop()
    }

    private fun handleQuickAdd() {
        val candidate = addField.text.toString().trim()
        if (candidate.isEmpty()) {
            toast("Saisissez un mot ou entendu => voulu")
            return
        }
        val beforeRaw = Vocabulary.getRaw(this)
        val updatedRaw = VocabularyEntries.addLine(beforeRaw, candidate)
        if (updatedRaw == beforeRaw) {
            toast("Entrée déjà présente ou invalide")
            return
        }
        if (commitVocabularyEdit(beforeRaw, updatedRaw)) {
            addField.setText("")
        }
    }

    private fun removeEntry(entry: VocabularyEntry) {
        val beforeRaw = Vocabulary.getRaw(this)
        val updatedRaw = VocabularyEntries.removeLine(beforeRaw, entry.lineIndex)
        commitVocabularyEdit(beforeRaw, updatedRaw)
    }

    private fun showEditEntryDialog(entry: VocabularyEntry) {
        val beforeRaw = Vocabulary.getRaw(this)
        val field = styledInput("Mot ou entendu => voulu").apply {
            setText(entry.rawLine.trim())
            setSelection(text?.length ?: 0)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle("Modifier l’entrée")
            .setView(container)
            .setPositiveButton("Enregistrer") { _, _ ->
                val cleaned = field.text.toString().replace('\r', ' ').replace('\n', ' ')
                val updatedRaw = VocabularyEntries.updateLine(beforeRaw, entry.lineIndex, cleaned)
                commitVocabularyEdit(beforeRaw, updatedRaw)
            }
            .setNeutralButton("Supprimer") { _, _ ->
                val updatedRaw = VocabularyEntries.removeLine(beforeRaw, entry.lineIndex)
                commitVocabularyEdit(beforeRaw, updatedRaw)
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun showRawEditorDialog() {
        val originalRaw = Vocabulary.getRaw(this)
        val field = EditText(this).apply {
            setText(originalRaw)
            isSingleLine = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 10
            gravity = Gravity.TOP or Gravity.START
            hint = "Dydy\ndidi => Dydy"
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextColor(palette.ink)
            setHintTextColor(palette.inkMuted)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(palette.surface)
                setStroke(dp(1), palette.stroke)
            }
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setPadding(dp(16), dp(10), dp(16), dp(4))
            addView(field, ViewGroup.LayoutParams(LP_MATCH, LP_WRAP))
        }
        AlertDialog.Builder(this)
            .setTitle("Texte brut")
            .setMessage("Une correction par ligne, au format « entendu => voulu ».")
            .setView(scroll)
            .setPositiveButton("Enregistrer") { _, _ ->
                if (commitVocabularyEdit(originalRaw, field.text.toString())) {
                    toast("Vocabulaire enregistré")
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun commitVocabularyEdit(baseRaw: String, editedRaw: String): Boolean {
        return try {
            val reconciled = SyncVocabulary.reconcileEdit(baseRaw, editedRaw, Vocabulary.getRaw(this))
            Vocabulary.setRaw(this, reconciled)
            reloadEntries()
            true
        } catch (_: IllegalArgumentException) {
            Toast.makeText(this, "Vocabulaire invalide ou trop volumineux", Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun reloadEntries() {
        allEntries = VocabularyEntries.parse(Vocabulary.getRaw(this))
        applyFilter()
    }

    private fun applyFilter() {
        val query = searchField.text?.toString().orEmpty()
        val filtered = VocabularyEntries.filter(allEntries, query)
        adapter.submitList(filtered)
        countView.text = if (query.isBlank()) {
            "${allEntries.size} entrée(s)"
        } else {
            "${filtered.size} / ${allEntries.size} entrée(s)"
        }
        if (filtered.isEmpty()) {
            emptyView.text = if (allEntries.isEmpty()) {
                "Aucune entrée pour l’instant. Ajoutez un mot ou une règle ci-dessus."
            } else {
                "Aucun résultat pour « ${query.trim()} »."
            }
            emptyView.visibility = View.VISIBLE
        } else {
            emptyView.visibility = View.GONE
        }
    }

    private fun styledInput(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        isSingleLine = true
        maxLines = 1
        inputType = InputType.TYPE_CLASS_TEXT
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

    private fun dp(value: Int) = ThemeTokens.dp(this, value)
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private inner class VocabularyAdapter(
        private val onEdit: (VocabularyEntry) -> Unit,
        private val onDelete: (VocabularyEntry) -> Unit,
    ) : RecyclerView.Adapter<VocabularyAdapter.EntryViewHolder>() {

        private var items: List<VocabularyEntry> = emptyList()

        fun submitList(next: List<VocabularyEntry>) {
            items = next
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EntryViewHolder {
            val colors = palette
            val card = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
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
                setPadding(dp(14), dp(8), dp(6), dp(8))
                background = rowBg
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(LP_MATCH, LP_WRAP).apply {
                    bottomMargin = dp(8)
                }
            }
            val label = TextView(parent.context).apply {
                textSize = 16f
                setTextColor(colors.ink)
                minHeight = dp(36)
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f)
            }
            val delete = TextView(parent.context).apply {
                text = "✕"
                textSize = 16f
                setTextColor(colors.inkMuted)
                gravity = Gravity.CENTER
                minWidth = dp(44)
                minHeight = dp(44)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            }
            row.addView(label)
            row.addView(delete)
            return EntryViewHolder(row, label, delete)
        }

        override fun onBindViewHolder(holder: EntryViewHolder, position: Int) {
            val entry = items[position]
            holder.label.text = if (entry.target != null) {
                "${entry.source} → ${entry.target}"
            } else {
                entry.source
            }
            holder.row.setOnClickListener { onEdit(entry) }
            holder.delete.contentDescription = "Supprimer ${entry.source}"
            holder.delete.setOnClickListener { onDelete(entry) }
        }

        override fun getItemCount(): Int = items.size

        private inner class EntryViewHolder(
            val row: LinearLayout,
            val label: TextView,
            val delete: TextView,
        ) : RecyclerView.ViewHolder(row)
    }

    companion object {
        private const val LP_MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val LP_WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
