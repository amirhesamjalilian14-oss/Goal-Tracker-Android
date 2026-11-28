package com.goaltracker.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.print.PrintAttributes
import android.print.PrintManager
import android.content.Context
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** All documents are delivered through the user's Storage Access Framework provider. */
class DocumentBridge(private val activity: MainActivity) {
    private val io = Executors.newSingleThreadExecutor()
    private var pending: File? = null
    private var busy = false

    fun restoreState(state: Bundle?) {
        val path = state?.getString("document_pending")
        pending = path?.let { File(it) }?.takeIf { it.parentFile == activity.cacheDir && it.isFile }
        busy = state?.getBoolean("document_busy", false) == true
    }

    fun saveState(out: Bundle) {
        out.putBoolean("document_busy", busy)
        pending?.let { out.putString("document_pending", it.absolutePath) }
    }

    fun saveJson(name: String, text: String) = activity.runOnUiThread {
        if (busy) { result("error"); return@runOnUiThread }
        busy = true
        io.execute {
            try {
                require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
                val file = File.createTempFile("masir-", ".json", activity.cacheDir)
                file.writeText(text, Charsets.UTF_8)
                activity.runOnUiThread { chooseDestination(file, name, "application/json") }
            } catch (_: Exception) { activity.runOnUiThread { finish("error") } }
        }
    }

    fun openBackup() = activity.runOnUiThread {
        if (busy) { result("error"); return@runOnUiThread }
        busy = true
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain"))
            }
            activity.startActivityForResult(intent, OPEN)
        } catch (_: Exception) { finish("error") }
    }

    // Android's system print UI offers "Save as PDF" and then its own destination picker.
    // It does not expose the resulting file URI to this app, so never claim it was saved.
    fun exportPdf(name: String) = activity.runOnUiThread {
        try {
            val manager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
            val attrs = PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build()
            Toast.makeText(activity, "در پنجره چاپ، ذخیره به صورت PDF را انتخاب کن", Toast.LENGTH_LONG).show()
            manager.print(name.removeSuffix(".pdf"), activity.webView.createPrintDocumentAdapter(name), attrs)
        } catch (_: Exception) { result("error") }
    }

    private fun chooseDestination(file: File, name: String, mime: String) {
        pending = file
        try {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mime
                putExtra(Intent.EXTRA_TITLE, name.replace(Regex("[/\\\\]"), "-"))
            }
            activity.startActivityForResult(intent, CREATE)
        } catch (_: Exception) { finish("error") }
    }

    fun onResult(request: Int, code: Int, data: Intent?): Boolean {
        if (request != CREATE && request != OPEN) return false
        val uri = data?.data
        if (code != Activity.RESULT_OK || uri == null) { finish("cancelled"); return true }
        if (request == CREATE) {
            val file = pending
            if (file == null || !file.isFile) { finish("error"); return true }
            io.execute {
                try {
                    val output = activity.contentResolver.openOutputStream(uri, "wt") ?: error("No output stream")
                    output.use { dest -> file.inputStream().use { it.copyTo(dest) }; dest.flush() }
                    activity.runOnUiThread { finish("saved") }
                } catch (_: Exception) { activity.runOnUiThread { finish("error") } }
            }
        } else {
            io.execute {
                try {
                    val text = activity.contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(8192)
                        val bytes = java.io.ByteArrayOutputStream()
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            require(bytes.size() + count <= MAX_BYTES)
                            bytes.write(buffer, 0, count)
                        }
                        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
                    } ?: error("No input stream")
                    activity.runOnUiThread {
                        busy = false
                        activity.webView.evaluateJavascript("window.nativeBackupText && window.nativeBackupText(${JSONObject.quote(text)})", null)
                    }
                } catch (_: Exception) { activity.runOnUiThread { finish("error") } }
            }
        }
        return true
    }

    private fun finish(status: String) {
        pending?.delete(); pending = null; busy = false; result(status)
    }
    private fun result(status: String) {
        activity.webView.evaluateJavascript("window.nativeFileResult && window.nativeFileResult(${JSONObject.quote(status)})", null)
    }
    companion object {
        private const val CREATE = 201
        private const val OPEN = 202
        private const val MAX_BYTES = 10 * 1024 * 1024
    }
}
