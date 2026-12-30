package app.eddy.browser.settings

import android.app.Application
import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import app.eddy.browser.R
import app.eddy.browser.browser.BrowserViewModel
import app.eddy.browser.ui.components.EmptyState
import app.eddy.browser.util.CrashLog
import app.eddy.browser.util.str

/**
 * The stack [CrashLog] wrote when the app last died, with actions to get it out of the device by hand.
 * Reading it here is the point: a crash that only leaves a system dialog is gone as soon as it is dismissed.
 */
@Composable
fun CrashLogSettings(vm: BrowserViewModel) {
    val context = LocalContext.current
    val app = context.applicationContext as Application
    var log by remember { mutableStateOf(CrashLog.latest(app)) }
    val current = log
    if (current == null) {
        EmptyState(Icons.Rounded.CheckCircle, str(R.string.no_crash_logs), str(R.string.no_crash_logs_hint))
        SettingsFootnote(str(R.string.crash_log_native_hint))
        SettingsFootnote(str(R.string.crash_log_path, CrashLog.folder(app).absolutePath))
        return
    }
    val clipboard = LocalClipboardManager.current
    SettingsGroup(str(R.string.crash_log)) {
        ActionRow(str(R.string.copy_crash_log), {
            clipboard.setText(AnnotatedString(current))
            vm.snackbar(str(R.string.crash_log_copied))
        }, str(R.string.copy_crash_log_hint))
        GroupDivider()
        ActionRow(str(R.string.share_crash_log), {
            // A device with no app to receive text is possible; say so instead of failing silently.
            runCatching {
                context.startActivity(
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, str(R.string.crash_log))
                            .putExtra(Intent.EXTRA_TEXT, current),
                        str(R.string.share_crash_log),
                    ),
                )
            }.onFailure { vm.snackbar(str(R.string.no_app_can_open_this)) }
        }, str(R.string.copy_crash_log_hint))
        GroupDivider()
        ActionRow(str(R.string.clear_crash_log), {
            CrashLog.forget(app)
            log = null
            vm.snackbar(str(R.string.crash_log_cleared))
        }, str(R.string.clear_crash_log_hint))
    }
    SelectionContainer {
        Text(
            current,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    SettingsFootnote(str(R.string.crash_log_path, CrashLog.folder(app).absolutePath))
    SettingsFootnote(str(R.string.crash_log_native_hint))
}
