package io.github.shaonialife.cardeck.ui

import android.app.Activity
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import io.github.shaonialife.cardeck.R
import java.util.Locale

/** Shared compact completion panel for both ordinary logs and offline diagnostics. */
internal object ExportResultDialog {
    fun show(activity: Activity, fileName: String, bytes: Long, onShare: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_export_result, null)
        view.findViewById<TextView>(R.id.exportFileName).text = fileName
        view.findViewById<TextView>(R.id.exportFileMeta).text = "下载 / OnceCar · " + formatSize(bytes)
        val dialog = AlertDialog.Builder(activity).setView(view).create()
        view.findViewById<TextView>(R.id.exportDone).setOnClickListener { dialog.dismiss() }
        view.findViewById<TextView>(R.id.exportShare).setOnClickListener {
            dialog.dismiss()
            onShare()
        }
        dialog.setOnShowListener {
            val metrics = activity.resources.displayMetrics
            dialog.window?.apply {
                setBackgroundDrawableResource(android.R.color.transparent)
                addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                setLayout(
                    minOf((metrics.widthPixels * 0.90f).toInt(), (420 * metrics.density).toInt()),
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
        }
        dialog.show()
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
    }
}
