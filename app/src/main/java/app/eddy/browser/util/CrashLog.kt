package app.eddy.browser.util

import android.app.Application
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes the stack of an uncaught exception into the app's private files before the process dies, and keeps the
 * last few, so a crash can be read back from the settings screen instead of guessed at.
 *
 * The exception is never swallowed: once the file is written (or the write itself failed), the handler that was
 * installed before takes over, which is the one that shows the system crash dialog and kills the process.
 */
object CrashLog {
    private const val FOLDER = "crashes"
    private const val KEEP = 5
    private const val TAG = "EddyHosts"

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val context = app.applicationContext as Application
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                write(context, thread, throwable)
            } catch (e: Throwable) {
                // A full disk or a broken file system must not stop the process from dying as it should.
                Log.e(TAG, "could not write the crash log", e)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Newest first. */
    fun saved(app: Application): List<File> = folder(app).listFiles()?.sortedByDescending { it.name }.orEmpty()

    fun latest(app: Application): String? =
        saved(app).firstOrNull()?.let { file -> runCatching { file.readText() }.getOrNull() }

    fun forget(app: Application) {
        folder(app).listFiles()?.forEach { it.delete() }
    }

    fun folder(app: Application): File = File(app.filesDir, FOLDER)

    private fun write(app: Application, thread: Thread, throwable: Throwable): File {
        val folder = folder(app).apply { mkdirs() }
        val now = Date()
        val text = buildString {
            appendLine("time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(now)}")
            appendLine("thread: ${thread.name} (id ${thread.id})")
            appendLine("app: ${app.packageName}")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})")
            appendLine("---")
            // getStackTraceString walks the whole cause chain and the suppressed exceptions.
            append(Log.getStackTraceString(throwable))
        }
        val file = File(folder, "crash-${SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(now)}-${thread.id}.txt")
        file.writeText(text)
        saved(app).drop(KEEP).forEach { it.delete() }
        Log.e(TAG, "crash written to ${file.absolutePath}", throwable)
        return file
    }
}
