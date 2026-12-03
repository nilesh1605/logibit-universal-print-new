package com.logibit.universalprint

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.print.PrintJobInfo
import android.print.PrintManager
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("last_print_settings", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (18 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this).apply { addView(root) }
        root.addView(TextView(this).apply {
            text = "Logibit Universal Print"
            textSize = 25f
        })
        root.addView(TextView(this).apply {
            text = "Choose your default page layout. These settings are applied when Logibit renders a PDF for a supported USB printer."
            textSize = 15f
            setPadding(0, pad / 2, 0, pad)
        })

        fun section(label: String): Spinner {
            root.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setPadding(0, pad / 2, 0, 4)
            })
            return Spinner(this).also { root.addView(it, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        }
        fun spinner(label: String, values: List<String>, key: String, default: Int): Spinner {
            val view = section(label)
            view.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, values)
            view.setSelection(prefs.getInt(key, default).coerceIn(values.indices))
            view.onItemSelectedListener = SimpleSelectionListener { position ->
                prefs.edit().putInt(key, position).apply()
            }
            return view
        }

        spinner("Page scaling", listOf("Fit to Page", "Actual Size (100%)", "Fill Page", "Custom Scale"), "layout_mode", 0)
        val scaleLabel = TextView(this).apply { textSize = 14f; setPadding(0, pad / 2, 0, 2) }
        root.addView(scaleLabel)
        val scale = SeekBar(this).apply {
            max = 175
            progress = (prefs.getInt("layout_scale", 100) - 25).coerceIn(0, 175)
        }
        root.addView(scale)
        fun updateScale() {
            val value = scale.progress + 25
            scaleLabel.text = "Custom scale: $value%"
            prefs.edit().putInt("layout_scale", value).apply()
        }
        scale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) { updateScale() }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        updateScale()

        spinner("Paper size", listOf("A4", "A5", "Letter", "Original document size"), "layout_paper", 0)
        spinner("Orientation", listOf("Auto", "Portrait", "Landscape"), "layout_orientation", 0)
        spinner("Pages per sheet", listOf("1 page per sheet", "2 pages per sheet", "4 pages per sheet"), "layout_pages_per_sheet", 0)
        spinner("Margins", listOf("Printer default", "Narrow", "Normal", "Wide"), "layout_margins", 0)

        root.addView(Button(this).apply {
            text = "Open Android Print Settings"
            setOnClickListener { startActivity(Intent(Settings.ACTION_PRINT_SETTINGS)) }
        })
        root.addView(Button(this).apply {
            text = "Recover Stuck Logibit Jobs"
            setOnClickListener { confirmRecoverStuckJobs() }
        })
        root.addView(Button(this).apply {
            text = "Restart Logibit Print Service"
            setOnClickListener { showServiceRestartSteps() }
        })
        root.addView(TextView(this).apply {
            text = "Recovery only cancels stuck jobs belonging to Logibit. To restart the print service, Android requires you to turn it off and on in Print Settings."
            textSize = 13f
            setPadding(0, pad / 2, 0, pad)
        })

        root.addView(TextView(this).apply {
            text = "Connect a USB OTG printer, enable Logibit in Android Print Services, then print from any app. Layout settings are remembered for your next job."
            textSize = 13f
            setPadding(0, pad, 0, 0)
        })
        setContentView(scroll)
    }

    private fun confirmRecoverStuckJobs() {
        val manager = getSystemService(PRINT_SERVICE) as PrintManager
        val stuckJobs = manager.printJobs.filter { job ->
            val info = job.info
            info.printerId?.serviceName?.packageName == packageName &&
                (info.state == PrintJobInfo.STATE_QUEUED ||
                 info.state == PrintJobInfo.STATE_STARTED ||
                 info.state == PrintJobInfo.STATE_BLOCKED)
        }
        if (stuckJobs.isEmpty()) {
            Toast.makeText(this, "No stuck Logibit print jobs found.", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Recover print queue")
            .setMessage("Cancel ${stuckJobs.size} stuck Logibit job(s)? Completed jobs and jobs from other print services will not be touched.")
            .setNegativeButton("Keep jobs", null)
            .setPositiveButton("Cancel stuck jobs") { _, _ ->
                var cancelled = 0
                stuckJobs.forEach { job ->
                    try { job.cancel(); cancelled++ } catch (e: Exception) {
                        android.util.Log.w("LogibitMain", "Could not cancel print job", e)
                    }
                }
                Toast.makeText(this, "Requested cancellation for $cancelled Logibit job(s).", Toast.LENGTH_LONG).show()
            }
            .show()
    }

    private fun showServiceRestartSteps() {
        AlertDialog.Builder(this)
            .setTitle("Restart Logibit Print Service")
            .setMessage("Android manages print-service processes. In Print Settings, open Logibit Universal Print, turn the service off, wait a few seconds, then turn it on again. This refreshes the service binding. Use Recover Stuck Logibit Jobs first if a job is still queued.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Open Print Settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_PRINT_SETTINGS))
            }
            .show()
    }
    private class SimpleSelectionListener(private val changed: (Int) -> Unit) :
        android.widget.AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) = changed(position)
        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
    }
}
