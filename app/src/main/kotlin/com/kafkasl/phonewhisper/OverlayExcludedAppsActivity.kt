package com.kafkasl.phonewhisper

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch

internal class OverlayExcludedAppsActivity : AppCompatActivity() {

    private lateinit var prefs: OverlaySuppressionPrefs
    private val appItems = mutableListOf<AppInfo>()
    private lateinit var adapter: AppAdapter

    data class AppInfo(
        val packageName: String,
        val appName: String,
        val icon: Drawable?,
        var excluded: Boolean
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = OverlaySuppressionPrefs(this)
        setContentView(R.layout.activity_overlay_excluded_apps)

        val rootBg = findViewById<View>(R.id.rootBg)
        rootBg.background = NotebookBackgroundDrawable(this)

        val titleView = findViewById<TextView>(R.id.titleView)
        titleView.typeface = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.caveat)

        val switchManual = findViewById<MaterialSwitch>(R.id.switchManualHidden)
        switchManual.isChecked = prefs.manualHidden
        switchManual.setOnCheckedChangeListener { _, isChecked ->
            prefs.manualHidden = isChecked
        }

        val switchCamera = findViewById<MaterialSwitch>(R.id.switchAutoHideCamera)
        switchCamera.isChecked = prefs.autoHideOnCamera
        switchCamera.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoHideOnCamera = isChecked
        }

        val switchPerms = findViewById<MaterialSwitch>(R.id.switchAutoHidePerms)
        switchPerms.isChecked = prefs.autoHideOnPermissionDialogs
        switchPerms.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoHideOnPermissionDialogs = isChecked
        }

        val recyclerView = findViewById<RecyclerView>(R.id.recyclerViewApps)
        recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = AppAdapter(appItems) { pkg, excluded ->
            prefs.setExcluded(pkg, excluded)
        }
        recyclerView.adapter = adapter

        loadInstalledApps()
    }

    private fun loadInstalledApps() {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = pm.queryIntentActivities(intent, 0)
        val currentExcluded = prefs.excludedPackages
        val myPkg = packageName

        val list = mutableListOf<AppInfo>()
        for (resolve in resolveInfos) {
            val pkg = resolve.activityInfo.packageName
            if (pkg == myPkg) continue
            val appName = resolve.loadLabel(pm).toString()
            val icon = resolve.loadIcon(pm)
            list.add(AppInfo(pkg, appName, icon, currentExcluded.contains(pkg)))
        }
        list.sortBy { it.appName.lowercase() }

        appItems.clear()
        appItems.addAll(list)
        adapter.notifyDataSetChanged()
    }

    class AppAdapter(
        private val items: List<AppInfo>,
        private val onToggle: (String, Boolean) -> Unit
    ) : RecyclerView.Adapter<AppAdapter.ViewHolder>() {

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val iconView: ImageView = view.findViewById(R.id.appIcon)
            val nameView: TextView = view.findViewById(R.id.appName)
            val pkgView: TextView = view.findViewById(R.id.appPkg)
            val switchView: MaterialSwitch = view.findViewById(R.id.appSwitch)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_excluded_app, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.nameView.text = item.appName
            holder.pkgView.text = item.packageName
            holder.iconView.setImageDrawable(item.icon)
            holder.switchView.setOnCheckedChangeListener(null)
            holder.switchView.isChecked = item.excluded
            holder.switchView.setOnCheckedChangeListener { _, isChecked ->
                item.excluded = isChecked
                onToggle(item.packageName, isChecked)
            }
        }

        override fun getItemCount() = items.size
    }
}
