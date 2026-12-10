package com.davy.data.remote.tls

import android.content.Context
import com.davy.data.local.dao.AccountDao
import com.davy.data.local.entity.AccountEntity
import com.davy.domain.model.HostPin
import com.davy.domain.model.HostPins
import com.davy.ui.util.NotificationHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Certificate pins accepted by the user, looked up by host for one [PinScope].
 *
 * An account pins its server host (certificate_fingerprint), when it differs its files host
 * (files_certificate_fingerprint), and further DAV hosts (extra_certificate_pins). While an account
 * or files URL is being set up, the accepted fingerprint is held here until [consumeAccepted] moves
 * it into the account.
 */
@Singleton
class CertificatePins @Inject constructor(
    private val accountDao: AccountDao,
    @ApplicationContext private val context: Context
) : PinLookup {

    // Host -> port (-1: not known) -> fingerprint accepted in the open dialog: two ports may show two certificates.
    private val accepted = ConcurrentHashMap<String, Map<Int, String>>()

    // Blocking DB read: runs only for a certificate the platform rejected or a pinned connection.
    override fun pinsForHost(host: String, scope: PinScope): Set<String> {
        val h = host.lowercase()
        val dialog = accepted[h]?.values?.toSet().orEmpty()

        fun stored(id: Long?) = id?.let { accountDao.getByIdBlocking(it) }?.pinsForHost(h).orEmpty()
        return when (scope) {
            PinScope.Setup -> dialog
            is PinScope.Adding -> dialog + stored(scope.accountId)
            is PinScope.Account -> stored(scope.id) + if (scope.withAccepted) dialog else emptySet()
        }
    }

    // Account -> origins of its own requests rejected on a host it has no pin for
    // (a home set or collection found later).
    private val rejected = ConcurrentHashMap<Long, Set<String>>()

    /** Origins the settings check probes besides the account's URLs, so their certificate can be trusted there. */
    fun rejectedOrigins(accountId: Long): Set<String> = rejected[accountId].orEmpty()

    /** Forgets [origin] of account [accountId]: probed without a rejected certificate. */
    fun forgetRejected(accountId: Long, origin: String) {
        rejected.computeIfPresent(accountId) { _, origins -> (origins - origin).ifEmpty { null } }
    }

    /** Accepts [fingerprint] for [host] for requests made before an account stores it. */
    fun accept(host: String, fingerprint: String, port: Int = -1) {
        accepted.merge(host.lowercase(), mapOf(port to fingerprint)) { old, new -> old + new }
    }

    /** Forgets the fingerprints accepted for [host] that no account stored. */
    fun discard(host: String) {
        accepted.remove(host.lowercase())
    }

    /** The fingerprint accepted for the host and port of [url] during account creation, removed on read. */
    fun consumeAccepted(url: String): String? = url.toHttpUrlOrNull()?.let(::take)

    /** Fingerprints accepted for the hosts and ports of [urls] other than those of [except], removed on read. */
    fun consumeAcceptedHosts(urls: List<String?>, except: List<String?>): List<HostPin> {
        val skip = except.mapNotNull { it?.toHttpUrlOrNull()?.let { url -> url.host.lowercase() to url.port } }.toSet()
        return urls
            .mapNotNull { it?.toHttpUrlOrNull() }
            .distinctBy { it.host.lowercase() to it.port }
            .filter { (it.host.lowercase() to it.port) !in skip }
            .mapNotNull { url -> take(url)?.let { HostPin(url.host.lowercase(), it, url.port) } }
    }

    /** Removes the fingerprint accepted for the port of [url], else one accepted without a known port. */
    private fun take(url: HttpUrl): String? {
        var taken: String? = null
        accepted.computeIfPresent(url.host.lowercase()) { _, ports ->
            val port = if (url.port in ports) url.port else -1
            taken = ports[port]
            (ports - port).ifEmpty { null }
        }
        return taken
    }

    /** Interceptor that reports a rejected certificate of a known account, then rethrows. */
    val notifyingInterceptor = Interceptor { chain ->
        try {
            chain.proceed(chain.request())
        } catch (e: IOException) {
            e.findUntrustedCertificate()?.let { notifyAccount(it, chain.request()) }
            throw e
        }
    }

    /**
     * Only the account the request belongs to: a setup request has its own dialog. A host the account
     * does not serve counts when it is the requested one (a collection found later), never a redirect target.
     */
    private fun notifyAccount(e: UntrustedCertificateException, request: Request) {
        val scope = (PinScope.of(request) as? PinScope.Account)?.takeIf { e.host.isNotEmpty() }
        val account = scope?.let { accountDao.getByIdBlocking(it.id) } ?: return
        val requested = request.url.host.equals(e.host, ignoreCase = true) && (e.port < 0 || request.url.port == e.port)
        val served = account.serves(e.host, e.port)
        if (!served && !requested) return
        if (!served) rejected.merge(account.id, setOf(request.url.resolve("/").toString())) { old, new -> old + new }
        NotificationHelper.showCertificateNotification(
            context = context,
            accountId = account.id,
            accountName = account.accountName,
            host = e.host,
            newFingerprint = e.fingerprint,
            previousFingerprint = e.previousFingerprint
        )
    }
}

/** True when the server or files URL is [host] on [port] (negative: any port), or [host] has its own pin. */
internal fun AccountEntity.serves(host: String, port: Int): Boolean =
    listOfNotNull(serverUrl, filesUrl).mapNotNull { it.toHttpUrlOrNull() }
        .any { it.host.equals(host, ignoreCase = true) && (port < 0 || it.port == port) } ||
        HostPins.parse(extraCertificatePins).any {
            it.host == host.lowercase() && (port < 0 || it.port < 0 || it.port == port)
        }

/** Pins of this account for [host]: the account pin on the server host, the files pin (else the account pin) on the files host. */
internal fun AccountEntity.pinsForHost(host: String): Set<String> {
    val h = host.lowercase()
    val pins = mutableSetOf<String>()
    if (h == serverUrl.toHttpUrlOrNull()?.host) certificateFingerprint?.let { pins += it }
    if (h == filesUrl?.toHttpUrlOrNull()?.host) (filesCertificateFingerprint ?: certificateFingerprint)?.let { pins += it }
    pins += HostPins.forHost(extraCertificatePins, h)
    return pins
}
