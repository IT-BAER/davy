package com.davy.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.davy.R
import com.davy.data.remote.tls.UntrustedCertificateException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.DateFormat

/** Where an accepted certificate goes. */
enum class TrustTarget {
    /** The account pin: the host is the server host (and maybe the files host too). */
    SERVER,
    /** The files pin: the host is the files host only. */
    FILES,
    /** Memory only, until the files URL being validated on this host is saved with it. */
    PENDING_FILES_URL,

    /** The pin of a host the account's calendars or address books are on. */
    DAV_HOST,
    /** Not trusted: no host of the account, for example a redirect target. */
    NONE
}

/** What the user sees before trusting a certificate the platform rejected. */
data class CertificatePrompt(
    val host: String,
    val fingerprint: String,
    val previousFingerprint: String?,
    val subject: String,
    val issuer: String,
    val validUntil: String,
    /** -1 when the TLS layer did not know it. */
    val port: Int = -1
) {
    /** True when [host] and [port] (if known) are those of one of [urls]; an account pin covers only its own hosts. */
    fun isForHostOf(urls: List<String?>): Boolean = host.isNotEmpty() && urls.any { matches(it?.toHttpUrlOrNull()) }

    private fun matches(url: HttpUrl?): Boolean =
        url != null && url.host.equals(host, ignoreCase = true) && (port < 0 || url.port == port)

    /** Own hosts first, then a typed files URL, then the collection hosts ([davUrls]); any other host gets nothing. */
    fun trustFor(
        serverUrl: String?,
        filesUrl: String?,
        pendingFilesUrl: String?,
        davUrls: List<String?> = emptyList(),
    ): TrustTarget =
        when {
            isForHostOf(listOf(serverUrl)) -> TrustTarget.SERVER
            isForHostOf(listOf(filesUrl)) -> TrustTarget.FILES
            isForHostOf(listOf(pendingFilesUrl)) -> TrustTarget.PENDING_FILES_URL
            isForHostOf(davUrls) -> TrustTarget.DAV_HOST
            else -> TrustTarget.NONE
        }

    companion object {
        fun from(e: UntrustedCertificateException) = CertificatePrompt(
            host = e.host,
            fingerprint = e.fingerprint,
            previousFingerprint = e.previousFingerprint,
            subject = e.certificate.subjectX500Principal.name,
            issuer = e.certificate.issuerX500Principal.name,
            validUntil = DateFormat.getDateInstance(DateFormat.MEDIUM).format(e.certificate.notAfter),
            port = e.port
        )
    }
}

@Composable
fun CertificateTrustDialog(
    prompt: CertificatePrompt,
    onTrust: () -> Unit,
    onReject: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onReject,
        title = {
            Text(
                stringResource(
                    if (prompt.previousFingerprint != null) R.string.certificate_changed_title else R.string.certificate_dialog_title
                )
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(
                        if (prompt.previousFingerprint != null) R.string.certificate_dialog_changed else R.string.certificate_dialog_intro,
                        prompt.host
                    )
                )
                Spacer(Modifier.height(12.dp))
                SelectionContainer {
                    Column {
                        prompt.previousFingerprint?.let {
                            Text(stringResource(R.string.certificate_old_fingerprint, it), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(8.dp))
                        }
                        Text(stringResource(R.string.certificate_new_fingerprint, prompt.fingerprint), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.certificate_subject, prompt.subject), style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.certificate_issuer, prompt.issuer), style = MaterialTheme.typography.bodySmall)
                        Text(stringResource(R.string.certificate_valid_until, prompt.validUntil), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onTrust) { Text(stringResource(R.string.certificate_trust)) } },
        dismissButton = { TextButton(onClick = onReject) { Text(stringResource(R.string.certificate_reject)) } }
    )
}
