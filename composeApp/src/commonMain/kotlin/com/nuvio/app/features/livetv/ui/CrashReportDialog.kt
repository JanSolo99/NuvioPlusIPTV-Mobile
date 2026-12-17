package com.nuvio.app.features.livetv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.app.core.ui.DialogButton
import com.nuvio.app.core.ui.DialogButtonStyle
import com.nuvio.app.core.ui.DialogButtons
import com.nuvio.app.core.ui.DialogSurface
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.nuvio
import kotlinx.coroutines.CancellationException
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_close
import nuvio.composeapp.generated.resources.livetv_crash_report_empty
import nuvio.composeapp.generated.resources.livetv_crash_report_failed
import nuvio.composeapp.generated.resources.livetv_crash_report_loading
import nuvio.composeapp.generated.resources.livetv_crash_report_subtitle
import nuvio.composeapp.generated.resources.livetv_crash_report_title
import nuvio.composeapp.generated.resources.livetv_report_copied_full
import nuvio.composeapp.generated.resources.livetv_report_copied_short
import nuvio.composeapp.generated.resources.livetv_report_copy_full
import nuvio.composeapp.generated.resources.livetv_report_copy_short
import nuvio.composeapp.generated.resources.livetv_report_share
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun CrashReportDialog(onDismiss: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    var report by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            report = CrashReportPlatform.load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    val clipboard = LocalClipboardManager.current
    val share = rememberReportSharer()
    val title = stringResource(Res.string.livetv_crash_report_title)
    val copiedShort = stringResource(Res.string.livetv_report_copied_short)
    val copiedFull = stringResource(Res.string.livetv_report_copied_full)
    val text = report.orEmpty()
    val lines = remember(text) { text.lines() }
    DialogSurface(onDismissRequest = onDismiss, title = title, message = stringResource(Res.string.livetv_crash_report_subtitle)) {
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.weight(1f, fill = false).heightIn(max = 420.dp).fillMaxWidth(),
        ) {
            if (text.isEmpty()) item {
                Text(
                    stringResource(when {
                        loading -> Res.string.livetv_crash_report_loading
                        failed -> Res.string.livetv_crash_report_failed
                        else -> Res.string.livetv_crash_report_empty
                    }),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textMuted,
                )
            } else items(lines) { line ->
                Text(line, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = tokens.colors.textPrimary)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6)) {
            DialogButtons {
                DialogButton(
                    text = stringResource(Res.string.livetv_report_copy_short),
                    enabled = text.isNotEmpty(),
                    onClick = {
                        clipboard.setText(AnnotatedString(if (text.length > 1900) text.take(1897) + "..." else text))
                        NuvioToastController.show(copiedShort)
                    },
                )
                DialogButton(
                    text = stringResource(Res.string.livetv_report_copy_full),
                    enabled = text.isNotEmpty(),
                    onClick = {
                        clipboard.setText(AnnotatedString(text))
                        NuvioToastController.show(copiedFull)
                    },
                )
            }
            DialogButtons {
                if (share != null) DialogButton(
                    text = stringResource(Res.string.livetv_report_share),
                    style = DialogButtonStyle.Primary,
                    enabled = text.isNotEmpty(),
                    onClick = { share(title, text) },
                )
                DialogButton(text = stringResource(Res.string.action_close), onClick = onDismiss)
            }
        }
    }
}
