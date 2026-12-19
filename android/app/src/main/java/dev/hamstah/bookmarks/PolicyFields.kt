package dev.hamstah.bookmarks

import org.json.JSONObject

// Android's JSONObject getters silently coerce strings, booleans and fractional
// numbers. Policies must match the types checked by the publisher.
private fun Any.checkedText(key: String): String {
    // Match the publisher: Kotlin's whitespace (including U+001C–001F) plus BOM.
    require(this is String && any { !it.isWhitespace() && it != '\uFEFF' }) { key }
    return this
}

internal fun JSONObject.policyText(key: String, maxLength: Int = Int.MAX_VALUE): String =
    get(key).checkedText(key).also { require(it.length <= maxLength) { key } }

internal fun JSONObject.policyStrings(key: String): List<String> = getJSONArray(key).run {
    List(length()) { i -> get(i).checkedText(key) }
}

internal fun JSONObject.policyNumber(key: String): Double {
    val value = get(key)
    require(value is Number) { key }
    return value.toDouble().also { require(it.isFinite()) { key } }
}

internal fun Any.policyInt(): Int {
    require(this is Number && toDouble() == toInt().toDouble() && toInt() >= 0)
    return toInt()
}

private val hostPattern = Regex("""[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*""")
internal fun String.policyHost() = also { require(hostPattern.matches(it)) }
