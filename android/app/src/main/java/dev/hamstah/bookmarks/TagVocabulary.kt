package dev.hamstah.bookmarks

import java.text.Normalizer

private val separators = Regex("[\\s\\p{Z}_‐‑–-]+")
private val english = Regex("[a-z]+")
private val unchanged = setOf("news", "series", "species", "analysis", "physics", "mathematics", "graphics", "economics", "politics")

// Only for comparing proposals. Never rename, stem or merge the user's stored tags.
internal fun topicWord(word: String): String {
    if (word.length < 4 || !word.endsWith('s') || word in unchanged || !english.matches(word)) return word
    return when {
        word.endsWith("ss") || word.endsWith("us") || word.endsWith("is") -> word
        word.length > 4 && word.endsWith("ies") && !word.endsWith("ookies") && !word.endsWith("ovies") -> word.dropLast(3) + "y"
        word.endsWith("sses") || word.endsWith("ches") || word.endsWith("shes") || word.endsWith("xes") -> word.dropLast(2)
        else -> word.dropLast(1)
    }
}

// Limit automatic spelling reconciliation to equivalent forms. Fuzzy and
// semantic matches still require explicit review in the tag manager.
private val spellings = mapOf(
    "colour" to "color", "favourite" to "favorite", "behaviour" to "behavior",
    "centre" to "center", "theatre" to "theater", "organisation" to "organization",
    "optimisation" to "optimization", "visualisation" to "visualization",
    "modelling" to "modeling", "travelling" to "traveling", "licence" to "license",
)

internal fun suggestionKey(label: String): String {
    val words = Normalizer.normalize(label, Normalizer.Form.NFKC).trim().lowercase().split(separators)
    return words.joinToString("") { word ->
        val singular = topicWord(word)
        spellings[singular] ?: singular
    }
}

// Advisory only: never use these looser matches to suppress or rewrite labels.
private val concepts = buildMap {
    for (group in listOf(
        listOf("ai", "artificial intelligence"), listOf("ml", "machine learning"),
        listOf("llm", "large language model"), listOf("nlp", "natural language processing"),
        listOf("js", "javascript"), listOf("ts", "typescript"), listOf("k8s", "kubernetes"),
        listOf("ux", "user experience"), listOf("ui", "user interface"),
        listOf("programming", "coding", "software development"), listOf("infosec", "information security", "cybersecurity"),
        listOf("oss", "open source", "open source software"), listOf("db", "database"),
        listOf("photo", "photography"), listOf("car", "automobile", "auto"), listOf("bike", "bicycle"),
        listOf("film", "movie", "cinema"), listOf("travel", "trip"), listOf("food", "cooking", "recipe"),
        listOf("diy", "do it yourself"), listOf("how to", "tutorial", "guide"), listOf("book", "reading"),
    )) for (name in group) put(suggestionKey(name), group.first())
}

// One insertion, deletion, substitution or adjacent transposition. Avoid
// quadratic edit-distance matrices and noisy matches between short acronyms.
private fun nearSpelling(a: String, b: String): Boolean {
    if (a.length > b.length) return nearSpelling(b, a)
    if (a.length < 5 || b.length - a.length > 1 || !a.all(Char::isLetter) || !b.all(Char::isLetter)) return false
    val i = a.indices.firstOrNull { a[it] != b[it] } ?: return true
    if (a.length < b.length) return a.regionMatches(i, b, i + 1, a.length - i)
    return a.regionMatches(i + 1, b, i + 1, a.length - i - 1) ||
        (i + 1 < a.length && a[i] == b[i + 1] && a[i + 1] == b[i] &&
            a.regionMatches(i + 2, b, i + 2, a.length - i - 2))
}

internal fun mergeReason(source: String, candidate: String): String? = when {
    source == candidate -> "Variant"
    concepts[source] != null && concepts[source] == concepts[candidate] -> "Meaning"
    nearSpelling(source, candidate) -> "Spelling"
    else -> null
}

/** Library tags arrive in popularity order. Use the exact spelling first, then a close variant. */
internal fun suggestionsFor(candidates: List<String>, vocabulary: List<String>, blocked: List<String>): List<String> {
    val seen = blocked.mapTo(HashSet(), ::suggestionKey)
    val wanted = linkedMapOf<String, String>()
    for (candidate in candidates) {
        val key = suggestionKey(candidate)
        if (key.isNotEmpty() && seen.add(key)) wanted[key] = candidate
    }
    if (wanted.isEmpty() || vocabulary.isEmpty()) return wanted.values.toList()
    val preferred = mutableMapOf<String, String>()
    for (label in vocabulary) {
        val key = suggestionKey(label)
        val candidate = wanted[key] ?: continue
        if (key !in preferred || label.equals(candidate, ignoreCase = true)) preferred[key] = label
    }
    return wanted.map { (key, name) -> preferred[key] ?: name }
}
