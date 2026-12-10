package com.davy.domain.model

import androidx.compose.runtime.Immutable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Domain model representing a Nextcloud server account.
 * 
 * This is the business logic representation, separate from the database entity.
 * 
 * @property id Unique account identifier
 * @property accountName Unique account name (e.g., "user@nextcloud.example.com")
 * @property serverUrl Base URL of the Nextcloud server
 * @property username Username for authentication
 * @property displayName Human-readable display name
 * @property email Account email address
 * @property calendarEnabled Whether calendar sync is enabled
 * @property contactsEnabled Whether contacts sync is enabled
 * @property tasksEnabled Whether tasks sync is enabled
 * @property createdAt Timestamp when account was created (milliseconds since epoch)
 * @property lastAuthenticatedAt Timestamp of last successful authentication
 * @property authType Authentication method
 * @property certificateFingerprint SHA-256 fingerprint of server certificate
 */
@Immutable
data class Account(
    val id: Long,
    val accountName: String,
    val serverUrl: String,
    val username: String,
    val displayName: String?,
    val email: String?,
    val calendarEnabled: Boolean,
    val contactsEnabled: Boolean,
    val tasksEnabled: Boolean,
    val createdAt: Long,
    val lastAuthenticatedAt: Long?,
    val authType: AuthType,
    val certificateFingerprint: String?,
    val notes: String? = null,  // User notes/comments for this account
    val filesEnabled: Boolean = false,
    val filesUrl: String? = null,
    val filesPinsWifiOnly: Boolean = false,
    val filesCertificateFingerprint: String? = null,
    /** Pins of DAV hosts besides the server and files host, see [HostPins]. */
    val extraCertificatePins: String? = null
) {
    /**
     * Get display name or fallback to username
     */
    fun getDisplayNameOrUsername(): String = displayName ?: username
    
    /**
     * Check if any sync is enabled
     */
    fun hasSyncEnabled(): Boolean = calendarEnabled || contactsEnabled || tasksEnabled

    /**
     * Files turned on with [url] as root. [accepted] is a certificate trusted for the files host while
     * the URL was checked: the account pin when the server host has none, else the files pin.
     */
    fun withFilesUrl(url: String, accepted: String?): Account {
        val filesHost = hostOf(url)
        val kept = filesCertificateFingerprint.takeIf { filesHost != null && filesHost == hostOf(filesUrl) }
        if (filesHost != null && filesHost == hostOf(serverUrl)) {
            val serverPin = certificateFingerprint ?: accepted
            return copy(
                filesEnabled = true,
                filesUrl = url,
                certificateFingerprint = serverPin,
                filesCertificateFingerprint = (accepted ?: kept).takeIf { it != serverPin },
            )
        }
        return copy(filesEnabled = true, filesUrl = url, filesCertificateFingerprint = accepted ?: kept)
    }

    // Same parser as the pin lookup: java.net.URI has no host for underscore or non-ASCII names.
    private fun hostOf(url: String?): String? = url?.toHttpUrlOrNull()?.host
}

/** Certificate pin of a further host; [port] -1 covers every port of the host. */
data class HostPin(
    val host: String,
    val fingerprint: String,
    val port: Int = -1,
)

/** Certificate pins of further hosts, one "host fingerprint [port]" line each; lines without a port predate 1.3.0. */
object HostPins {
    fun parse(text: String?): List<HostPin> =
        text
            .orEmpty()
            .lineSequence()
            .map { it.trim().split(' ') }
            .filter { it.size in 2..COLUMNS_WITH_PORT && it[0].isNotEmpty() && it[1].isNotEmpty() }
            .mapNotNull { parts ->
                val port = parts.getOrNull(2)?.let { it.toIntOrNull() ?: return@mapNotNull null } ?: -1
                HostPin(parts[0].lowercase(), parts[1], port)
            }.toList()

    /** Fingerprints pinned for [host] on any port: the TLS check knows the host only. */
    fun forHost(text: String?, host: String): Set<String> =
        parse(text).filter { it.host == host.lowercase() }.map { it.fingerprint }.toSet()

    /** [text] with [host] on [port] pinned to [fingerprint]; replaces that port and the lines that cover every port. */
    fun with(text: String?, host: String, fingerprint: String, port: Int = -1): String {
        val pin = HostPin(host.lowercase(), fingerprint, port)
        val kept = parse(text).filterNot { it.host == pin.host && (it.port == port || it.port < 0 || port < 0) }
        return format(kept + pin)!!
    }

    fun format(pins: List<HostPin>): String? =
        pins
            .joinToString("\n") { "${it.host} ${it.fingerprint}" + if (it.port < 0) "" else " ${it.port}" }
            .takeIf { it.isNotEmpty() }

    private const val COLUMNS_WITH_PORT = 3
}

/**
 * Authentication type enumeration
 */
enum class AuthType {
    /** Basic HTTP authentication with username/password */
    BASIC,
    
    /** OAuth2 bearer token authentication */
    BEARER,
    
    /** Nextcloud app-specific password */
    APP_PASSWORD
}
