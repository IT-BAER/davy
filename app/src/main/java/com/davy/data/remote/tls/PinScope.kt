package com.davy.data.remote.tls

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import okhttp3.Request
import kotlin.coroutines.CoroutineContext

/**
 * Whose certificate pins a request may use. A certificate one account trusted never carries the
 * request of another account, so a second account on the same host asks once for itself.
 */
sealed interface PinScope {
    /** A stored account: its own pins, and with [withAccepted] also those of its open trust dialog. */
    data class Account(
        val id: Long,
        val withAccepted: Boolean = false,
    ) : PinScope

    /** Setup before an account exists: only certificates accepted in the open trust dialog. */
    data object Setup : PinScope

    /** An account being added: certificates accepted in its dialog, and the pins of [accountId] once stored. */
    class Adding : PinScope {
        @Volatile var accountId: Long? = null
    }

    companion object {
        private val current = ThreadLocal<PinScope?>()

        /** Coroutine context that gives [scope] to the requests made inside it. */
        fun context(scope: PinScope): CoroutineContext = current.asContextElement(scope)

        /** Runs [block] with the pins of account [id]. */
        suspend fun <T> forAccount(id: Long, block: suspend CoroutineScope.() -> T): T =
            withContext(context(Account(id)), block)

        /** Scope of [request]: its tag, else that of the running coroutine, else [Setup]. */
        fun of(request: Request): PinScope = request.tag(PinScope::class.java) ?: current() ?: Setup

        internal fun current(): PinScope? = current.get()

        /** Runs [block] with [scope] on this thread: the TLS handshake of a call runs on its calling thread. */
        internal fun <T> on(scope: PinScope, block: () -> T): T {
            val previous = current.get()
            current.set(scope)
            try {
                return block()
            } finally {
                current.set(previous)
            }
        }
    }
}
