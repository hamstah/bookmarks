package dev.hamstah.bookmarks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.work.WorkManager
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import javax.jmdns.impl.DNSStatefulObject
import kotlin.concurrent.thread

private const val CHANNEL = "wifi-host"
private const val START = "dev.hamstah.bookmarks.START_WIFI_HOST"
private const val STOP = "dev.hamstah.bookmarks.STOP_WIFI_HOST"
private const val CONFIRM = "dev.hamstah.bookmarks.CONFIRM_WIFI_HOST"
private const val NOTIFICATIONS_REQUIRED = "Enable Wi-Fi sharing notifications so you can see and stop sharing."
private const val DNS_FAILED = "Couldn't announce the web address on this Wi-Fi network."
private const val NAME_TAKEN = "That name is in use on this network. Choose another hostname."
private const val START_FAILED = "Couldn't start Wi-Fi sharing. Check your network and that port $WEB_PORT is free."

private fun NotificationManager.enabled() = areNotificationsEnabled() &&
    (getNotificationChannel(CHANNEL)?.importance ?: NotificationManager.IMPORTANCE_NONE) != NotificationManager.IMPORTANCE_NONE

private fun NetworkCapabilities.directWifi() = hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
    !hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
    hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)

private fun LinkProperties.wifiLink(network: Network): WifiLink? {
    val local = linkAddresses.firstOrNull { it.address is Inet4Address && it.address.isSiteLocalAddress } ?: return null
    return WifiLink(network.networkHandle, interfaceName ?: return null, local.address as Inet4Address, local.prefixLength)
}

private fun ConnectivityManager.activeWifi(): WifiLink? {
    val network = activeNetwork ?: return null
    if (getNetworkCapabilities(network)?.directWifi() != true) return null
    val link = getLinkProperties(network)?.wifiLink(network)
    return if (activeNetwork == network) link else null
}

// Guarded by WifiHost. No intent carries credentials or permission to restart after process death.
private var currentHost: Hosting? = null
private var hostError = ""

internal object WifiHost {
    fun currentWifi(context: Context) = context.getSystemService(ConnectivityManager::class.java)!!.activeWifi()

    @Synchronized fun start(context: Context, link: WifiLink?, hostname: String, verifier: String, newPassword: Boolean) {
        check(currentHost == null) { "Stop sharing before starting again." }
        val patch = JSONObject().put("webHostname", hostname).put("webVerifier", verifier)
        if (newPassword) patch.put("chromeDigest", JSONObject.NULL)
        saveSettings(context, patch)
        val notifications = context.getSystemService(NotificationManager::class.java)!!
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Wi-Fi sharing", NotificationManager.IMPORTANCE_LOW))
        hostError = when {
            !notifications.enabled() -> NOTIFICATIONS_REQUIRED
            link == null -> "Connect to Wi-Fi with a private IPv4 address and turn off any VPN."
            else -> ""
        }
        if (link != null && hostError.isEmpty()) {
            val host = Hosting(context.getSystemService(ConnectivityManager::class.java)!!, link, hostname, verifier)
            currentHost = host
            try {
                checkNotNull(context.startForegroundService(Intent(context, WifiHostService::class.java)
                    .setAction(START).setIdentifier(host.id)))
            } catch (_: RuntimeException) {
                currentHost = null
                hostError = "Couldn't start Wi-Fi sharing. Start it with Bookmarks open."
            }
        }
        webChanged()
    }

    @Synchronized fun stop() {
        // Signal even a pending start. Keep the notification until the listener and mDNS have closed.
        currentHost?.stop()
    }

    @Synchronized fun confirm(token: String) {
        check(currentHost?.confirm(token) == true) { "Wi-Fi changed again or sharing was stopped. Check Web access." }
    }

    @Synchronized fun runningClipper() = currentHost?.clipper

    @Synchronized fun reserveLogin() = checkNotNull(currentHost?.server) { "Start web access first." }.reserveLogin()

    @Synchronized fun status(): JSONObject {
        val host = currentHost
        val phase = host?.phase
        val running = host?.takeIf { it.running }
        val state = when {
            host == null -> if (hostError.isEmpty()) "off" else "error"
            phase == null -> "stopping"
            !phase.approved -> "paused"
            running == null -> "starting"
            else -> "running"
        }
        return JSONObject().put("state", state)
            .put("confirmToken", phase?.token)
            .put("wifiAddress", phase?.takeUnless { it.approved }?.link?.address?.hostAddress)
            .put("url", running?.url.orEmpty())
            .put("ipUrl", running?.let { "https://${phase?.link?.address?.hostAddress}:$WEB_PORT" }.orEmpty())
            .put("chromeCodeMs", running?.clipper?.remainingMs())
            .put("chromeCode", running?.clipper?.code())
            .put("fingerprint", running?.fingerprint.orEmpty()).put("error", hostError)
    }
}

private class Hosting(
    private val network: ConnectivityManager,
    initial: WifiLink,
    private val hostname: String,
    private val verifier: String,
) : ConnectivityManager.NetworkCallback() {
    val id = UUID.randomUUID().toString()
    val url = "https://$hostname.local:$WEB_PORT"
    var onChange: (() -> Unit)? = null
    var clipper: ChromePairing? = null
        private set
    var server: WebServer? = null
        private set
    var fingerprint = ""
        private set
    val running get() = clipper != null
    private val consent = WifiConsent(initial) {
        clipper?.cancel()
        clipper = null
        server = null
        fingerprint = ""
        changed()
    }
    val phase get() = consent.phase

    private fun changed() {
        onChange?.invoke()
        webChanged()
    }

    fun stop(error: String = "") = synchronized(WifiHost) {
        if (phase != null && currentHost === this) {
            hostError = error
            consent.stop()
        }
    }

    fun confirm(token: String) = synchronized(WifiHost) {
        phase?.token == token && consent.confirm(token, network.activeWifi())
    }

    override fun onAvailable(network: Network) = synchronized(WifiHost) {
        consent.available(network.networkHandle)
    }

    override fun onLost(network: Network) = synchronized(WifiHost) {
        consent.lost(network.networkHandle)
    }

    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = synchronized(WifiHost) {
        consent.capabilities(network.networkHandle, capabilities.directWifi())
    }

    override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = synchronized(WifiHost) {
        consent.properties(network.networkHandle, properties.wifiLink(network))
    }

    // Only the worker for the current approval may open sockets or end the session with an error.
    private fun valid(run: WifiConsent.Phase) = synchronized(WifiHost) {
        if (phase === run) consent.recheck(network.activeWifi())
        phase === run
    }

    private fun fail(run: WifiConsent.Phase, error: String) = synchronized(WifiHost) {
        if (valid(run)) stop(error)
    }

    fun serve(context: Context) {
        network.registerDefaultNetworkCallback(this)
        try {
            // One worker owns all resources. Finish closing the old HTTPS server, clients,
            // advertisement and multicast lock before acting on even an immediate confirmation.
            while (true) {
                val run = synchronized(WifiHost) { phase } ?: return
                if (!run.approved) {
                    run.ended.await()
                    continue
                }
                try {
                    if (!context.getSystemService(NotificationManager::class.java)!!.enabled()) return stop(NOTIFICATIONS_REQUIRED)
                    if (valid(run)) share(context, run, checkNotNull(run.link))
                } catch (_: SecurityException) {
                    fail(run, "Allow local network access to share over Wi-Fi.")
                } catch (_: Exception) {
                    fail(run, START_FAILED)
                }
            }
        } finally {
            network.unregisterNetworkCallback(this)
        }
    }

    private fun share(context: Context, run: WifiConsent.Phase, link: WifiLink) {
        val wifi = context.getSystemService(WifiManager::class.java)!!
        val multicast = wifi.createMulticastLock("bookmarks:mdns")
        multicast.acquire()
        try {
            // Supply the name on the address too, avoiding a reverse DNS lookup in JmDNS.
            val address = InetAddress.getByAddress(hostname, link.address.address)
            JmDNS.create(address, hostname).use { dns ->
                if (!valid(run)) return
                dns.setDelegate { _, _ -> fail(run, DNS_FAILED) }
                val service = ServiceInfo.create("_https._tcp.local.", hostname, WEB_PORT, "path=/")
                dns.registerService(service)
                advertise(context, run, dns, service)
            }
        } finally {
            multicast.release()
        }
    }

    private fun advertise(context: Context, run: WifiConsent.Phase, dns: JmDNS, service: ServiceInfo) {
        val expected = "$hostname.local."
        fun nameMatches() = dns.hostName.equals(expected, true) && service.server.equals(expected, true) &&
            service.name.equals(hostname, true)

        // JmDNS 3.6 registers asynchronously and can rename both the host and the instance during probing.
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!(dns as DNSStatefulObject).isAnnounced || !(service as DNSStatefulObject).isAnnounced) {
            if (!nameMatches()) return fail(run, NAME_TAKEN)
            if (SystemClock.elapsedRealtime() >= deadline) return fail(run, DNS_FAILED)
            if (run.ended.await(200, TimeUnit.MILLISECONDS)) return
        }
        if (!valid(run)) return
        if (!nameMatches()) return fail(run, NAME_TAKEN)
        val pairing = phoneClipper(context)
        WebServer(context, run, hostname, verifier, pairing).use { server ->
            synchronized(WifiHost) {
                if (!valid(run)) return
                server.start { fail(run, "The HTTPS listener closed. Start web access again.") }
                if (!nameMatches()) return fail(run, NAME_TAKEN)
                fingerprint = server.fingerprint
                clipper = pairing
                this.server = server
                changed()
            }
            // A later probe can also change the name. Never direct clients to a different host.
            while (!run.ended.await(2, TimeUnit.SECONDS)) {
                if (!nameMatches()) return fail(run, NAME_TAKEN)
            }
        }
    }
}

class WifiHostService : Service() {
    private var hosting: Hosting? = null
    private var observing: WifiConsent.Phase? = null
    // Sharing can outlive the React instance and its UI observers.
    private val sync by lazy { WorkManager.getInstance(this).getWorkInfosLiveData(syncQuery()) }
    private val syncObserver = androidx.lifecycle.Observer<List<androidx.work.WorkInfo>> { WebEvents.publish(library = false) }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val host = synchronized(WifiHost) { currentHost }
        if (host == null || intent == null) {
            stopSelf(startId)
        } else when (intent.action) {
            START -> if (intent.identifier == host.id && hosting == null) start(host)
            STOP -> if (intent.identifier == host.id) host.stop()
            CONFIRM -> intent.identifier?.let { host.confirm(it) }
        }
        return START_NOT_STICKY
    }

    private fun start(host: Hosting) {
        hosting = host
        try {
            synchronized(WifiHost) {
                startForeground(WEB_PORT, notification(host))
                host.onChange = {
                    val phase = host.phase
                    mainExecutor.execute { refresh(host, phase) }
                }
            }
        } catch (_: RuntimeException) {
            host.stop("Couldn't show the Wi-Fi sharing notification. Check notification permissions.")
            finishHosting(host)
            return
        }
        thread(name = "bookmarks-wifi") {
            try {
                host.serve(applicationContext)
            } catch (_: RuntimeException) {
                host.stop(START_FAILED)
            } finally {
                mainExecutor.execute { finishHosting(host) }
            }
        }
    }

    private fun refresh(host: Hosting, phase: WifiConsent.Phase?) = synchronized(WifiHost) {
        if (hosting !== host || host.phase !== phase) return@synchronized
        if (observing !== phase) unobserve()
        if (phase == null) return@synchronized
        if (!host.running) {
            update(host)
        } else if (observing == null) {
            observing = phase
            sync.observeForever(syncObserver)
            WebEvents.observeConnections { count ->
                mainExecutor.execute {
                    synchronized(WifiHost) {
                        if (hosting === host && observing === phase && host.phase === phase && host.running) update(host, count)
                    }
                }
            }
        }
    }

    private fun unobserve() {
        if (observing == null) return
        observing = null
        WebEvents.observeConnections(null)
        sync.removeObserver(syncObserver)
    }

    private fun finishHosting(host: Hosting) {
        if (hosting === host) {
            unobserve()
            hosting = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        synchronized(WifiHost) {
            host.onChange = null
            if (currentHost === host) {
                currentHost = null
                webChanged()
            }
        }
    }

    override fun onDestroy() {
        unobserve()
        synchronized(WifiHost) {
            hosting?.onChange = null
            hosting?.stop()
            hosting = null
        }
        super.onDestroy()
    }

    private fun update(host: Hosting, count: Int? = null) {
        try {
            getSystemService(NotificationManager::class.java)!!.notify(WEB_PORT, notification(host, count))
        } catch (_: SecurityException) {
            host.stop(NOTIFICATIONS_REQUIRED)
        }
    }

    private fun notification(host: Hosting, count: Int? = null): Notification {
        // Intent identity (not extras) binds Stop to this session and Share to one prompt.
        fun command(action: String, id: String) = PendingIntent.getService(this, 0,
            Intent(this, WifiHostService::class.java).setAction(action).setIdentifier(id), PendingIntent.FLAG_IMMUTABLE)
        val stop = command(STOP, host.id)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val closeIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel)
        val shareIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_share)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(shareIcon).setContentIntent(open).setDeleteIntent(stop).setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        val phase = host.phase
        val token = phase?.token
        val text = when {
            token != null -> {
                builder.setContentTitle("Sharing paused · Trust this Wi-Fi?")
                    .addAction(Notification.Action.Builder(shareIcon, "Share on this Wi-Fi", command(CONFIRM, token))
                        .setAuthenticationRequired(true).build())
                "Wi-Fi changed. Share Bookmarks here? Phone IP: ${phase.link?.address?.hostAddress}"
            }
            phase != null && !phase.approved -> {
                builder.setContentTitle("Wi-Fi sharing paused")
                "Connect to trusted Wi-Fi without a VPN to choose whether to share."
            }
            count != null -> {
                builder.setContentTitle("Sharing Bookmarks over Wi-Fi")
                "${connectionText(count)} · ${host.url}"
            }
            else -> {
                builder.setContentTitle("Starting Wi-Fi sharing")
                host.url
            }
        }
        return builder.setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(token == null)
            .addAction(Notification.Action.Builder(closeIcon, "Stop", stop).build())
            .build()
    }
}
