package com.kafkasl.phonewhisper

import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class OverlayExcludedAppsActivity : AppCompatActivity() {

    private val palette: ThemePalette
        get() = ThemeTokens.palette(this)

    private lateinit var prefs: OverlaySuppressionPrefs
    private lateinit var switchManual: MaterialSwitch
    private lateinit var switchCamera: MaterialSwitch
    private lateinit var switchPerms: MaterialSwitch
    private lateinit var searchField: EditText
    private lateinit var emptyView: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: AppAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private val iconExecutor: ExecutorService = Executors.newFixedThreadPool(2)
    private val iconCache = ConcurrentHashMap<String, Drawable>()
    private val allApps = mutableListOf<AppInfo>()
    private var syncingSwitches = false

    private val bridgeObserver: () -> Unit = {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                syncStateFromPrefs()
            }
        }
    }

    data class AppInfo(
        val packageName: String,
        val appName: String,
        val resolveInfo: ResolveInfo,
        var excluded: Boolean,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = OverlaySuppressionPrefs(this)

        val padH = dp(20)
        val padTop = dp(14)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(LP_MATCH, LP_MATCH)
            background = NotebookBackgroundDrawable(this@OverlayExcludedAppsActivity)
            setPadding(padH, padTop, padH, 0)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(padH + bars.left, padTop + bars.top, padH + bars.right, bars.bottom)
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
            text = "Masquage & apps exclues"
            textSize = 32f
            setTextColor(palette.ink)
            ResourcesCompat.getFont(this@OverlayExcludedAppsActivity, R.font.caveat)?.let { typeface = it }
            setPadding(0, dp(2), 0, dp(10))
        })

        val switchesCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(palette.surface)
                setStroke(dp(1), palette.stroke)
            }
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP).apply {
                bottomMargin = dp(14)
            }
        }

        switchManual = styledSwitch("Masquer la pastille maintenant (manuel)") { isChecked ->
            prefs.manualHidden = isChecked
            OverlayQuickTileService.requestRefresh(this)
            if (OverlayService.isRunning && Settings.canDrawOverlays(this)) {
                runCatching {
                    startForegroundService(
                        Intent(this, OverlayService::class.java)
                            .setAction(OverlayService.ACTION_REFRESH_SUPPRESSION)
                    )
                }
            }
        }
        switchCamera = styledSwitch("Masquer quand la caméra tourne") { isChecked ->
            prefs.autoHideOnCamera = isChecked
        }
        switchPerms = styledSwitch("Masquer sur les dialogues d'autorisation") { isChecked ->
            prefs.autoHideOnPermissionDialogs = isChecked
        }

        switchesCard.addView(switchManual)
        switchesCard.addView(dividerLine())
        switchesCard.addView(switchCamera)
        switchesCard.addView(dividerLine())
        switchesCard.addView(switchPerms)
        root.addView(switchesCard)

        root.addView(TextView(this).apply {
            text = "Applications tierces (masquer la pastille au premier plan)"
            textSize = 14f
            setTextColor(palette.inkMuted)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(2), 0, dp(2), dp(8))
        })

        searchField = EditText(this).apply {
            hint = "Rechercher une application…"
            isSingleLine = true
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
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

        adapter = AppAdapter { pkg, excluded ->
            prefs.setExcluded(pkg, excluded)
        }
        recyclerView = RecyclerView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, 0, 1f)
            layoutManager = LinearLayoutManager(this@OverlayExcludedAppsActivity)
            clipToPadding = false
            setPadding(0, dp(4), 0, dp(88))
            adapter = this@OverlayExcludedAppsActivity.adapter
        }
        root.addView(recyclerView)

        setContentView(root)
        syncStateFromPrefs()
        loadInstalledApps()
    }

    override fun onStart() {
        super.onStart()
        OverlaySuppressionBridge.observeStateChanges(bridgeObserver)
    }

    override fun onResume() {
        super.onResume()
        syncStateFromPrefs()
    }

    override fun onStop() {
        OverlaySuppressionBridge.unobserveStateChanges(bridgeObserver)
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        iconExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun syncStateFromPrefs() {
        syncingSwitches = true
        try {
            switchManual.isChecked = prefs.manualHidden
            switchCamera.isChecked = prefs.autoHideOnCamera
            switchPerms.isChecked = prefs.autoHideOnPermissionDialogs
        } finally {
            syncingSwitches = false
        }
        val excludedSet = prefs.excludedPackages
        var changed = false
        for (item in allApps) {
            val nowExcluded = excludedSet.contains(item.packageName)
            if (item.excluded != nowExcluded) {
                item.excluded = nowExcluded
                changed = true
            }
        }
        if (changed) applyFilter()
    }

    private fun loadInstalledApps() {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = pm.queryIntentActivities(intent, 0)
        val currentExcluded = prefs.excludedPackages
        val myPkg = packageName

        val list = resolveInfos
            .asSequence()
            .filter { resolve ->
                val pkg = resolve.activityInfo?.packageName
                !pkg.isNullOrBlank() && pkg != myPkg
            }
            .distinctBy { it.activityInfo.packageName }
            .map { resolve ->
                val pkg = resolve.activityInfo.packageName
                val appName = runCatching { resolve.loadLabel(pm)?.toString() }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: pkg
                AppInfo(
                    packageName = pkg,
                    appName = appName,
                    resolveInfo = resolve,
                    excluded = currentExcluded.contains(pkg),
                )
            }
            .sortedBy { it.appName.lowercase() }
            .toList()

        allApps.clear()
        allApps.addAll(list)
        applyFilter()
    }

    private fun applyFilter() {
        val query = searchField.text?.toString()?.trim().orEmpty()
        val filtered = if (query.isEmpty()) {
            allApps.toList()
        } else {
            allApps.filter {
                it.appName.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true)
            }
        }
        adapter.submitList(filtered)
        if (filtered.isEmpty()) {
            emptyView.text = if (allApps.isEmpty()) {
                "Aucune application tierce détectée."
            } else {
                "Aucun résultat pour « $query »."
            }
            emptyView.visibility = View.VISIBLE
        } else {
            emptyView.visibility = View.GONE
        }
    }

    private fun styledSwitch(label: String, onChanged: (Boolean) -> Unit): MaterialSwitch =
        MaterialSwitch(this).apply {
            text = label
            textSize = 15f
            minHeight = dp(48)
            setTextColor(palette.ink)
            greenTint()
            layoutParams = LinearLayout.LayoutParams(LP_MATCH, LP_WRAP)
            setOnCheckedChangeListener { _, isChecked ->
                if (!syncingSwitches) onChanged(isChecked)
            }
        }

    private fun dividerLine(): View = View(this).apply {
        setBackgroundColor(palette.line)
        layoutParams = LinearLayout.LayoutParams(LP_MATCH, dp(1)).apply {
            topMargin = dp(4)
            bottomMargin = dp(4)
        }
    }

    private fun MaterialSwitch.greenTint() {
        val colors = palette
        val track = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf((colors.green and 0x00FFFFFF) or 0x99000000.toInt(), colors.raised),
        )
        val thumb = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(colors.green, colors.inkMuted),
        )
        trackTintList = track
        thumbTintList = thumb
    }

    private fun dp(value: Int) = ThemeTokens.dp(this, value)

    private inner class AppAdapter(
        private val onToggle: (String, Boolean) -> Unit,
    ) : RecyclerView.Adapter<AppAdapter.ViewHolder>() {

        private var items: List<AppInfo> = emptyList()

        fun submitList(next: List<AppInfo>) {
            items = next
            notifyDataSetChanged()
        }

        inner class ViewHolder(
            val row: LinearLayout,
            val iconView: ImageView,
            val nameView: TextView,
            val pkgView: TextView,
            val switchView: MaterialSwitch,
        ) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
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
                setPadding(dp(12), dp(10), dp(10), dp(10))
                background = rowBg
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(LP_MATCH, LP_WRAP).apply {
                    bottomMargin = dp(8)
                }
            }
            val iconView = ImageView(parent.context).apply {
                contentDescription = null
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    marginEnd = dp(12)
                }
            }
            val textCol = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LP_WRAP, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            val nameView = TextView(parent.context).apply {
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(colors.ink)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val pkgView = TextView(parent.context).apply {
                textSize = 12f
                setTextColor(colors.inkMuted)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(nameView)
            textCol.addView(pkgView)

            val switchView = MaterialSwitch(parent.context).apply {
                minWidth = dp(48)
                minHeight = dp(48)
                greenTint()
            }
            row.addView(iconView)
            row.addView(textCol)
            row.addView(switchView)
            return ViewHolder(row, iconView, nameView, pkgView, switchView)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.nameView.text = item.appName
            holder.pkgView.text = item.packageName
            holder.iconView.tag = item.packageName

            val cached = iconCache[item.packageName]
            if (cached != null) {
                holder.iconView.setImageDrawable(cached)
            } else {
                holder.iconView.setImageDrawable(null)
                val pm = packageManager
                runCatching {
                    iconExecutor.execute {
                        if (isDestroyed || isFinishing) return@execute
                        val loaded = runCatching { item.resolveInfo.loadIcon(pm) }.getOrNull()
                            ?: runCatching { pm.getApplicationIcon(item.packageName) }.getOrNull()
                        if (loaded != null) {
                            iconCache[item.packageName] = loaded
                        }
                        mainHandler.post {
                            if (!isDestroyed && !isFinishing && holder.iconView.tag == item.packageName) {
                                holder.iconView.setImageDrawable(loaded)
                            }
                        }
                    }
                }
            }

            holder.switchView.setOnCheckedChangeListener(null)
            holder.switchView.isChecked = item.excluded
            holder.switchView.contentDescription = "Masquer la pastille dans ${item.appName}"
            holder.switchView.setOnCheckedChangeListener { _, isChecked ->
                item.excluded = isChecked
                onToggle(item.packageName, isChecked)
            }
            holder.row.setOnClickListener {
                holder.switchView.toggle()
            }
        }

        override fun getItemCount(): Int = items.size
    }

    companion object {
        private const val LP_MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val LP_WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
