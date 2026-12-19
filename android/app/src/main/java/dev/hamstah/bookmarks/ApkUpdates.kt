package dev.hamstah.bookmarks

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.facebook.react.modules.network.OkHttpClientProvider
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.HashingSink
import okio.buffer
import okio.sink
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private fun isLanAddress(address: InetAddress) =
    address.isSiteLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress ||
        (address is Inet6Address && (address.address[0].toInt() and 0xfe) == 0xfc)

internal fun apkOrigin(value: String): HttpUrl = value.toHttpUrl().also { url ->
    require(url.encodedPath == "/" && url.query == null && url.fragment == null &&
        url.username.isEmpty() && url.password.isEmpty()) { "Invalid update origin." }
    // OkHttp can skip its DNS callback entirely for literal addresses.
    val host = url.host
    if (!url.isHttps && (':' in host || host.all { it == '.' || it in '0'..'9' })) {
        require(isLanAddress(InetAddress.getByName(host))) { "Cleartext APK updates require a LAN address." }
    }
}

private val origin by lazy { apkOrigin(BuildConfig.UPDATE_ORIGIN) }

// Expo clones RN's client and appends its decompressor. An outer application
// interceptor sees the decoded bytes, even after redirects and for error bodies.
internal val boundExpoManifest = Interceptor { chain ->
    val request = chain.request()
    val response = chain.proceed(request)
    if (request.header("Expo-Protocol-Version") != null &&
        (request.url.encodedPath == "/manifest" || !response.isSuccessful)) {
        try {
            response.body?.requireWithin(1024 * 1024, "Expo manifest")
        } catch (e: IllegalStateException) {
            response.close()
            throw IOException("Couldn't read the Expo manifest.", e)
        } catch (e: IOException) {
            response.close()
            throw e
        }
    }
    response
}

internal fun configureUpdateNetworking() {
    OkHttpClientProvider.setOkHttpClientFactory {
        OkHttpClientProvider.createClientBuilder().addInterceptor(boundExpoManifest).build()
    }
}

// Only the handoff after completion can queue, not another concurrent check or download.
private val apkExecutor = ThreadPoolExecutor(0, 1, 20, TimeUnit.SECONDS, ArrayBlockingQueue(1))
private val apkBusy = AtomicBoolean()

internal fun <T> submitApkTask(task: () -> T, complete: (Result<T>) -> Unit): Boolean {
    if (!apkBusy.compareAndSet(false, true)) return false
    apkExecutor.execute {
        val result = try {
            Result.success(task())
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            apkBusy.set(false)
        }
        complete(result)
    }
    return true
}

// Filter the addresses OkHttp actually connects to, not a separate DNS preflight.
private object LanDns : Dns {
    override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).filter(::isLanAddress)
        .ifEmpty { throw UnknownHostException("The update server isn't on the LAN.") }
}

private val apkClient by lazy {
    OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .apply { if (!origin.isHttps) dns(LanDns) }
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
}

private inline fun <T> apkRequest(path: String, seconds: Long, read: (Response, ResponseBody) -> T): T {
    val url = origin.newBuilder().addPathSegments(path).build()
    val call = apkClient.newCall(Request.Builder().url(url).build())
    call.timeout().timeout(seconds, TimeUnit.SECONDS)
    try {
        return call.execute().use { response ->
            check(response.code == 200 || (path == "apk.json" && response.code == 204)) {
                "Update server returned HTTP ${response.code}."
            }
            read(response, checkNotNull(response.body))
        }
    } catch (e: IOException) {
        throw IllegalStateException("Couldn't fetch the update. Check local Wi-Fi, the update server and free space.", e)
    }
}

private fun JSONObject.positiveLong(key: String, maximum: Long): Long {
    val value = opt(key)
    require(value is Int || value is Long) { "Invalid APK $key." }
    return (value as Number).toLong().also { require(it in 1..maximum) { "Invalid APK $key." } }
}

private val apkDigest = Regex("[0-9a-f]{64}")

internal class ApkManifest(json: JSONObject) {
    val versionCode = json.positiveLong("versionCode", Int.MAX_VALUE.toLong())
    val versionName = json.opt("versionName") as? String ?: ""
    val sha256 = json.opt("sha256") as? String ?: ""
    private val size = json.positiveLong("size", 1L shl 30)

    init {
        require(json.length() == 4 && versionName.isNotBlank() && apkDigest.matches(sha256)) {
            "Invalid APK manifest."
        }
    }

    fun download(body: ResponseBody, target: File) {
        check(body.contentLength() == -1L || body.contentLength() == size) { "Unexpected APK size." }
        val source = body.source()
        val digest = HashingSink.sha256(target.sink())
        digest.buffer().use { it.write(source, size) }
        check(source.exhausted() && digest.hash.hex() == sha256) { "APK integrity check failed." }
    }
}

private val signingFlags get() = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())

internal fun verifiedMetadata(body: ResponseBody, signature: String?, signer: PublicKey): String {
    val proof = Base64.getDecoder().decode(requireNotNull(signature) { "Unsigned APK metadata." })
    body.requireWithin(16 * 1024, "Update manifest")
    val bytes = body.bytes()
    val verifier = Signature.getInstance("SHA256withRSA")
    verifier.initVerify(signer)
    verifier.update("Bookmarks APK metadata v1\u0000".toByteArray())
    verifier.update(bytes)
    check(verifier.verify(proof)) { "APK metadata signature didn't match this app." }
    return bytes.decodeToString()
}

// Accessed only from apkExecutor. Download using the authenticated offer, not JS-supplied sizes.
private var offeredApk: ApkManifest? = null

internal fun checkApk(context: Context): String {
    offeredApk = null
    return apkRequest("apk.json", 15) { response, body ->
        if (response.code == 204) return@apkRequest "null"
        val installed = context.packageManager.getPackageInfo(context.packageName, signingFlags)
        val signer = checkNotNull(installed.signingInfo?.apkContentsSigners?.singleOrNull())
        val key = CertificateFactory.getInstance("X.509").generateCertificate(signer.toByteArray().inputStream()).publicKey
        val metadata = verifiedMetadata(body, response.header("Bookmarks-Apk-Signature"), key)
        val offer = ApkManifest(JSONObject(metadata))
        if (offer.versionCode <= installed.longVersionCode) return@apkRequest "null"
        offeredApk = offer
        metadata
    }
}

// Never install a path supplied by JS or a leftover file from an earlier process.
@Volatile private var verifiedApk: File? = null

internal fun downloadApk(context: Context, manifest: String) {
    verifiedApk = null
    val update = checkNotNull(offeredApk?.takeIf { it.sha256 == JSONObject(manifest).optString("sha256") }) {
        "Check for updates again before downloading."
    }
    val pm = context.packageManager
    val installed = pm.getPackageInfo(context.packageName, signingFlags)
    check(update.versionCode > installed.longVersionCode) { "This APK isn't newer than the installed app." }

    // Only the final directory is shared through FileProvider.
    val pending = File(context.cacheDir, "pending-update.apk")
    val directory = File(context.cacheDir, "apk-updates")
    check(directory.isDirectory || directory.mkdir()) { "Couldn't create the update directory." }
    directory.listFiles()?.forEach { it.delete() }
    try {
        apkRequest("apk/${update.sha256}.apk", 600) { _, body -> update.download(body, pending) }
        val archive = checkNotNull(pm.getPackageArchiveInfo(pending.path, signingFlags)) { "Invalid or unsigned APK." }
        check(archive.packageName == installed.packageName && archive.longVersionCode == update.versionCode &&
            archive.versionName == update.versionName) { "APK doesn't match this app and update version." }
        val signer = archive.signingInfo
        check(signer != null && !signer.apkContentsSigners.isNullOrEmpty() &&
            installed.signingInfo?.signersMatchExactly(signer) == true) { "APK signing certificate doesn't match this app." }
        val ready = File(directory, "${update.sha256}.apk")
        check(pending.renameTo(ready)) { "Couldn't save the verified APK." }
        verifiedApk = ready
    } finally {
        pending.delete()
    }
}

fun Activity.installApk(): Boolean {
    val apk = checkNotNull(verifiedApk?.takeIf { it.isFile }) { "Download the update again before installing." }
    if (!packageManager.canRequestPackageInstalls()) {
        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        return false
    }
    val uri = FileProvider.getUriForFile(this, "$packageName.updates", apk)
    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    return true
}
