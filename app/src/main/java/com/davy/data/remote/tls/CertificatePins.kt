package com.davy.data.remote.tls

import android.content.Context
import com.davy.data.local.dao.AccountDao
import com.davy.data.local.entity.AccountEntity
import com.davy.ui.util.NotificationHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Certificate pins accepted by the user, looked up by host.
 *
 * An account pins its server host (certificate_fingerprint) and, when it differs, its files host
 * (files_certificate_fingerprint). While an account or files URL is being set up, the accepted
 * fingerprint is held here until [consumeAccepted] moves it into the account.
 */
@Singleton
class CertificatePins @Inject constructor(
    private val accountDao: AccountDao,
    @ApplicationContext private val context: Context
) : PinLookup {

    private val accepted = ConcurrentHashMap<String, String>()

    // Blocking DB read: runs only inside a TLS handshake the platform already rejected.
    override fun pinsForHost(host: String): Set<String> {
        val h = host.lowercase()
        val stored = accountDao.getPinnedBlocking().flatMap { it.pinsForHost(h) }
        return (stored + listOfNotNull(accepted[h])).toSet()
    }

    /** Accepts [fingerprint] for [host] for requests made before an account stores it. */
    fun accept(host: String, fingerprint: String) {
        accepted[host.lowercase()] = fingerprint
    }

    /** The fingerprint accepted for the host of [url] during account creation, removed on read. */
    fun consumeAccepted(url: String): String? =
        url.toHttpUrlOrNull()?.host?.lowercase()?.let { accepted.remove(it) }

    /** Interceptor that reports a rejected certificate of a known account, then rethrows. */
    val notifyingInterceptor = Interceptor { chain ->
        try {
            chain.proceed(chain.request())
        } catch (e: IOException) {
            e.findUntrustedCertificate()?.let { notifyAccounts(it) }
            throw e
        }
    }

    private fun notifyAccounts(e: UntrustedCertificateException) {
        val h = e.host.lowercase()
        if (h.isEmpty()) return
        accountDao.getAllBlocking().filter { h in it.hosts() }.forEach { account ->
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

    private fun AccountEntity.hosts(): Set<String> =
        listOfNotNull(serverUrl, filesUrl).mapNotNull { it.toHttpUrlOrNull()?.host?.lowercase() }.toSet()
}

/** Pins of this account for [host]: the account pin on the server host, the files pin (else the account pin) on the files host. */
internal fun AccountEntity.pinsForHost(host: String): Set<String> {
    val h = host.lowercase()
    val pins = mutableSetOf<String>()
    if (h == serverUrl.toHttpUrlOrNull()?.host) certificateFingerprint?.let { pins += it }
    if (h == filesUrl?.toHttpUrlOrNull()?.host) (filesCertificateFingerprint ?: certificateFingerprint)?.let { pins += it }
    return pins
}
