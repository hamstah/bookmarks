package dev.hamstah.bookmarks

import java.net.Inet4Address
import java.util.UUID
import java.util.concurrent.CountDownLatch

// Different Wi-Fi networks can assign the very same address on the same interface.
internal data class WifiLink(val network: Long, val device: String, val address: Inet4Address, val prefix: Int)

// Serialized by WifiHost. A phase lasts until the first change of link, confirmation or stop.
// Even returning to the original network requires a fresh decision after an interruption.
internal class WifiConsent(initial: WifiLink, private val changed: () -> Unit) {
    class Phase(val link: WifiLink?, val approved: Boolean) {
        val token = if (!approved && link != null) UUID.randomUUID().toString() else null
        val ended = CountDownLatch(1)
        // Request workers see revocation before the host publishes the new phase.
        val active get() = approved && ended.count != 0L
    }

    var phase: Phase? = Phase(initial, true)
        private set(next) {
            field?.ended?.countDown()
            field = next
            changed()
        }

    // Default-network callbacks deliver capabilities and link properties separately.
    // Do not query ConnectivityManager inside the callbacks or combine two networks' data.
    private var network: Long? = initial.network
    private var direct = true
    private var local: WifiLink? = initial

    fun available(handle: Long?) {
        if (network == handle) return
        network = handle
        direct = false
        local = null
        observe(null)
    }

    fun lost(handle: Long) {
        if (handle == network) available(null)
    }

    fun capabilities(handle: Long, directWifi: Boolean) {
        if (handle != network) return
        direct = directWifi
        observe(if (direct) local else null)
    }

    fun properties(handle: Long, link: WifiLink?) {
        if (handle != network) return
        local = link
        observe(if (direct) link else null)
    }

    private fun observe(link: WifiLink?) {
        val previous = phase ?: return
        if (previous.link != link) phase = Phase(link, false)
    }

    // A user action or the server worker can arrive before Android delivers a change.
    fun recheck(actual: WifiLink?) {
        if (actual != null) {
            network = actual.network
            direct = true
            local = actual
        }
        observe(actual)
    }

    fun confirm(token: String, actual: WifiLink?): Boolean {
        val pending = phase ?: return false
        if (pending.token != token) return false
        recheck(actual)
        if (phase !== pending) return false
        phase = Phase(actual, true)
        return true
    }

    fun stop() {
        if (phase != null) phase = null
    }
}
