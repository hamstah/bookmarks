package dev.hamstah.bookmarks

import org.junit.Assert.*
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class WifiConsentTest {
    private val home = WifiLink(1L, "wlan0", InetAddress.getByName("192.168.1.10") as Inet4Address, 24)
    private val other = home.copy(network = 2L)
    private var changes = 0
    private val consent = WifiConsent(home) { changes++ }

    @Test fun revokesAdmissionBeforePublishingThePauseAndNeverReactivatesTheOldPhase() {
        lateinit var serving: WifiConsent.Phase
        val host = WifiConsent(home) { assertFalse(serving.active) }
        serving = host.phase!!
        assertTrue(serving.active)
        host.recheck(other)
        val pending = host.phase!!
        assertFalse(pending.active)
        assertTrue(host.confirm(pending.token!!, other))
        assertTrue(host.phase!!.active)
        assertFalse(serving.active)
    }

    @Test fun replacementWithIdenticalAddressCancelsAccessBeforeNewLinkIsReady() {
        val serving = consent.phase!!
        consent.available(other.network)
        assertEquals(0L, serving.ended.count)
        assertFalse(consent.phase!!.approved)
        assertNull(consent.phase!!.token)
        consent.properties(other.network, other)
        consent.capabilities(home.network, true)
        assertNull(consent.phase!!.token)
        consent.capabilities(other.network, true)
        val prompt = consent.phase!!
        val token = prompt.token!!
        consent.lost(home.network)
        consent.properties(home.network, null)
        consent.available(other.network)
        consent.capabilities(other.network, true)
        consent.properties(other.network, other)
        assertSame(prompt, consent.phase)
        assertEquals(2, changes)
        assertTrue(consent.confirm(token, other))
        assertEquals(0L, prompt.ended.count)
        assertTrue(consent.phase!!.approved)
        assertEquals(other, consent.phase!!.link)
        assertFalse(consent.confirm(token, other))
    }

    @Test fun temporaryDisconnectCannotRestorePriorAccessOrReuseAPrompt() {
        consent.lost(home.network)
        consent.available(home.network)
        consent.capabilities(home.network, true)
        assertNull(consent.phase!!.token)
        consent.properties(home.network, home)
        val first = consent.phase!!.token!!
        consent.lost(home.network)
        assertFalse(consent.confirm(first, home))
        consent.available(home.network)
        consent.properties(home.network, home)
        consent.capabilities(home.network, true)
        val second = consent.phase!!.token!!
        assertFalse(consent.confirm(first, home))
        assertFalse(consent.phase!!.approved)
        assertTrue(consent.confirm(second, home))
    }

    @Test fun changedNetworkAtTapInvalidatesApprovalEvenBeforeCallbacksArrive() {
        consent.recheck(other)
        val stale = consent.phase!!.token!!
        assertFalse(consent.confirm(stale, home))
        val current = consent.phase!!.token!!
        assertEquals(home, consent.phase!!.link)
        assertFalse(consent.phase!!.approved)
        assertFalse(consent.confirm(stale, other))
        assertFalse(consent.confirm(current, null))
        assertFalse(consent.phase!!.approved)
        assertNull(consent.phase!!.token)
    }

    @Test fun changesDuringStartupInvalidateTheWorkerAndRequireFreshConsent() {
        for (next in listOf(home.copy(prefix = 16), home.copy(device = "wlan1"),
            home.copy(address = InetAddress.getByName("192.168.1.20") as Inet4Address))) {
            val starting = consent.phase!!
            consent.properties(home.network, next)
            assertEquals(0L, starting.ended.count)
            val token = consent.phase!!.token!!
            assertTrue(consent.confirm(token, next))
            val resumed = consent.phase!!
            consent.recheck(home)
            assertEquals(0L, resumed.ended.count)
            assertFalse(consent.phase!!.approved)
            assertTrue(consent.confirm(consent.phase!!.token!!, home))
        }
    }

    @Test fun unsuitableNetworkCannotBeConfirmedAndStopIsTerminal() {
        consent.capabilities(home.network, false)
        consent.properties(home.network, home)
        assertNull(consent.phase!!.token)
        assertFalse(consent.phase!!.approved)
        consent.capabilities(home.network, true)
        val pending = consent.phase!!
        val token = pending.token!!
        consent.stop()
        assertEquals(0L, pending.ended.count)
        consent.available(other.network)
        consent.capabilities(other.network, true)
        consent.properties(other.network, other)
        consent.recheck(home)
        assertFalse(consent.confirm(token, home))
        assertNull(consent.phase)
        val next = WifiConsent(other) { changes++ }
        next.recheck(home)
        assertFalse(next.confirm(token, home))
        assertFalse(next.phase!!.approved)
    }
}
