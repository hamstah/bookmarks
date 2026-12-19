package dev.hamstah.bookmarks

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

private val hostLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val random = SecureRandom()
private val encoder = Base64.getUrlEncoder().withoutPadding()
private fun randomBytes(count: Int) = ByteArray(count).also(random::nextBytes)

internal fun webHostname(input: String): String {
    val host = input.trim().lowercase().removeSuffix(".local")
    require(host.matches(hostLabel) && host.any { it in 'a'..'z' }) {
        "Use a single hostname with letters, digits and internal hyphens."
    }
    return host
}

private fun derive(password: String, salt: ByteArray): ByteArray {
    val spec = PBEKeySpec(password.toCharArray(), salt, 600_000, 256)
    return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
    finally { spec.clearPassword() }
}

internal fun webVerifier(password: String): String {
    require(password.length in 12..128 && password.isNotBlank()) { "Use a password of 12 to 128 characters." }
    val salt = randomBytes(16)
    return encoder.encodeToString(salt + derive(password, salt))
}

private fun passwordCheck(saved: ByteArray): (String) -> Boolean {
    val salt = saved.copyOfRange(0, 16)
    val expected = saved.copyOfRange(16, 48)
    return { password -> MessageDigest.isEqual(expected, derive(password, salt)) }
}

/** Sessions belong to one run of the server, not to the app or a Dropbox account. */
internal class WebAccess(
    private val matches: (String) -> Boolean,
    val authorization: String = encoder.encodeToString(randomBytes(16)),
    val now: () -> Long,
) {
    // The random salt changes on every password replacement, but survives a Wi-Fi restart.
    private constructor(saved: ByteArray, now: () -> Long) : this(passwordCheck(saved), sha256(saved.copyOfRange(0, 16)), now)
    constructor(verifier: String, now: () -> Long = SystemClock::elapsedRealtimeNanos) :
        this(Base64.getUrlDecoder().decode(verifier), now)

    private val sessions = linkedMapOf<String, Long>()
    private data class Failures(val count: Int, val until: Long)
    private val failures = linkedMapOf<InetAddress, Failures>()
    private val deriving = mutableSetOf<InetAddress>()
    private val starts = ArrayDeque<Long>()
    private val minute = TimeUnit.MINUTES.toNanos(1)

    private var reservation = ""
    private var reservedUntil = 0L
    private var reservedInUse = false

    // Phone-only. A code buys one password check, never a session. Untrusted attempts
    // cannot spend it, even by exhausting the ordinary per-source and global budgets.
    @Synchronized fun reserveLogin(): String {
        check(!reservedInUse) { "A reserved sign-in is already in progress." }
        reservation = random.nextInt(1_000_000).toString().padStart(6, '0') +
            random.nextInt(1_000_000).toString().padStart(6, '0')
        reservedUntil = now() + 5 * minute
        return reservation
    }

    fun login(source: InetAddress, password: String, code: String = ""): String? {
        val reserved = code.isNotEmpty()
        synchronized(this) {
            val time = now()
            if (source in deriving) throw Throttled()
            if (reserved) {
                if (time - reservedUntil >= 0 || !MessageDigest.isEqual(reservation.toByteArray(), code.toByteArray())) throw Throttled()
                reservation = ""
            } else failures[source]?.let {
                if (time - it.until >= 0) failures.remove(source)
                else if (it.count >= 5) throw Throttled()
            }
            if (password.length !in 12..128) {
                failed(source)
                return null
            }
            // Bound CPU and simultaneous workers even when attempts rotate source addresses.
            if (reserved) reservedInUse = true
            else {
                while (starts.isNotEmpty() && time - starts.first() >= minute) starts.removeFirst()
                if (deriving.size >= 2 || starts.size >= 20) throw Throttled()
                starts.addLast(time)
            }
            deriving.add(source)
        }

        // PBKDF2 must not hold up authenticated HTTP requests or event subscriptions.
        var accepted = false
        try {
            accepted = matches(password)
        } finally {
            synchronized(this) {
                deriving.remove(source)
                if (reserved) reservedInUse = false
                if (accepted) failures.remove(source) else failed(source)
            }
        }
        return if (accepted) issue() else null
    }

    private fun failed(source: InetAddress) {
        val count = failures.remove(source)?.count ?: 0
        if (failures.size >= 128) failures.remove(failures.keys.first())
        failures[source] = Failures(count + 1, now() + minute)
    }

    @Synchronized private fun issue(): String {
        val token = encoder.encodeToString(randomBytes(32))
        if (sessions.size >= 8) logout(sessions.keys.first())
        sessions[token] = now() + TimeUnit.HOURS.toNanos(8)
        return token
    }

    fun accepts(token: String) = expiresAt(token) != null

    @Synchronized fun expiresAt(token: String): Long? {
        val deadline = sessions[token] ?: return null
        if (now() - deadline < 0) return deadline
        logout(token)
        return null
    }

    @Synchronized fun logout(token: String) {
        if (sessions.remove(token) != null) WebEvents.revoke(this, token)
    }

    class Throttled : Exception()
}

internal fun phoneClipper(context: Context) = ChromePairing(
    { settings(context).optString("chromeDigest") },
    { digest -> saveSettings(context, JSONObject().put("chromeDigest", digest ?: JSONObject.NULL)) },
    SystemClock::elapsedRealtimeNanos,
)

// One phone-issued challenge per run. Only the verifier of the last successful
// pairing survives a restart. Generating a code does not disconnect the old client.
internal class ChromePairing(
    private val saved: () -> String,
    private val persist: (String?) -> Unit,
    private val now: () -> Long,
) {
    private var stopped = false
    private var challenge = ""
    private var deadline = 0L
    private var attempts = 0

    @Synchronized fun generate() {
        check(!stopped) { "Start web access first." }
        challenge = random.nextInt(100_000_000).toString().padStart(8, '0')
        deadline = now() + TimeUnit.MINUTES.toNanos(5)
        attempts = 5
        webChanged()
    }

    @Synchronized fun remainingMs(): Long = if (challenge.isEmpty()) 0 else
        TimeUnit.NANOSECONDS.toMillis(deadline - now()).coerceAtLeast(0)

    @Synchronized fun code() = if (remainingMs() > 0) challenge else ""

    @Synchronized fun exchange(host: String, origin: String, code: String): String? {
        if (remainingMs() == 0L) return null
        if (!MessageDigest.isEqual(challenge.toByteArray(), code.toByteArray())) {
            if (--attempts == 0) {
                challenge = ""
                webChanged()
            }
            return null
        }
        val token = encoder.encodeToString(randomBytes(32))
        persist(digest(host, origin, token))
        challenge = ""
        webChanged()
        return token
    }

    @Synchronized fun accepts(host: String, origin: String, token: String): Boolean {
        if (stopped || token.length != 43) return false
        return MessageDigest.isEqual(saved().toByteArray(), digest(host, origin, token).toByteArray())
    }

    private fun digest(host: String, origin: String, token: String) = sha256("$host\n$origin\n$token".toByteArray())

    @Synchronized fun revoke() {
        persist(null)
        challenge = ""
        webChanged()
    }

    @Synchronized fun cancel() {
        stopped = true
        challenge = ""
    }
}
