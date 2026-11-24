package com.autodp.injector

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Dedicated screen to choose an installed app: live search + a "show system apps" filter.
 * Returns the chosen package name to the caller via [EXTRA_PACKAGE].
 */
class AppPickerActivity : AppCompatActivity() {

    data class AppItem(
        val label: String,
        val pkg: String,
        val isSplit: Boolean,
        val isSystem: Boolean,
    )

    private lateinit var listView: ListView
    private lateinit var searchEdit: EditText
    private lateinit var showSystem: CheckBox
    private lateinit var progress: ProgressBar
    private lateinit var countView: TextView
    private lateinit var adapter: AppAdapter

    private var allApps: List<AppItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_picker)
        title = getString(R.string.pick_app_title)

        listView = findViewById(R.id.list)
        searchEdit = findViewById(R.id.search)
        showSystem = findViewById(R.id.show_system)
        progress = findViewById(R.id.progress)
        countView = findViewById(R.id.count)

        adapter = AppAdapter()
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            val item = adapter.getItem(position)
            setResult(RESULT_OK, Intent().putExtra(EXTRA_PACKAGE, item.pkg))
            finish()
        }

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = applyFilter()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        findViewById<Button>(R.id.clear).setOnClickListener { searchEdit.setText("") }
        showSystem.setOnCheckedChangeListener { _, _ -> applyFilter() }

        loadApps()
    }

    private fun loadApps() {
        progress.visibility = View.VISIBLE
        thread {
            val pm = packageManager
            val apps = pm.getInstalledApplications(0)
                .asSequence()
                .filter { it.sourceDir != null }
                .map {
                    AppItem(
                        label = pm.getApplicationLabel(it).toString(),
                        pkg = it.packageName,
                        isSplit = (it.splitSourceDirs?.isNotEmpty() == true),
                        isSystem = (it.flags and SYSTEM_FLAGS) != 0,
                    )
                }
                // Split apps first (the typical antisplit target), then alphabetical.
                .sortedWith(compareByDescending<AppItem> { it.isSplit }.thenBy { it.label.lowercase(Locale.ROOT) })
                .toList()

            runOnUiThread {
                allApps = apps
                progress.visibility = View.GONE
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val query = searchEdit.text.toString().trim().lowercase(Locale.ROOT)
        val includeSystem = showSystem.isChecked
        val filtered = allApps.filter { item ->
            (includeSystem || !item.isSystem) &&
                (query.isEmpty() ||
                    item.label.lowercase(Locale.ROOT).contains(query) ||
                    item.pkg.lowercase(Locale.ROOT).contains(query))
        }
        adapter.submit(filtered)
        countView.text = getString(R.string.app_count, filtered.size, allApps.size)
    }

    /** ListView adapter rendering icon + label + package; icons load lazily per row. */
    private inner class AppAdapter : BaseAdapter() {
        private var items: List<AppItem> = emptyList()

        fun submit(newItems: List<AppItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.row_app, parent, false)
            val item = items[position]
            val icon = view.findViewById<ImageView>(R.id.app_icon)
            try {
                icon.setImageDrawable(packageManager.getApplicationIcon(item.pkg))
            } catch (_: Throwable) {
                icon.setImageResource(android.R.drawable.sym_def_app_icon)
            }
            val tag = if (item.isSplit) getString(R.string.split_tag) + " " else ""
            view.findViewById<TextView>(R.id.app_label).text = tag + item.label
            view.findViewById<TextView>(R.id.app_pkg).text = item.pkg
            return view
        }
    }

    companion object {
        const val EXTRA_PACKAGE = "com.autodp.injector.extra.PACKAGE"
        private const val SYSTEM_FLAGS =
            ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
    }
}
