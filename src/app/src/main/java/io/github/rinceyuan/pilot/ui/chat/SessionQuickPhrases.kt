package io.github.rinceyuan.pilot.ui.chat

import io.github.rinceyuan.pilot.data.ChatTurn

enum class QuickPhraseSource {
    SESSION_PINNED,
    AUTO_LEARNED,
    GLOBAL
}

data class ResolvedQuickPhrase(
    val text: String,
    val source: QuickPhraseSource
) {
    val isSessionSpecific: Boolean
        get() = source != QuickPhraseSource.GLOBAL
}

internal object SessionQuickPhrases {
    private const val MIN_LEN = 2
    private const val MAX_LEN = 24
    private val URL_REGEX = Regex("""(?i)(https?://|www\.)""")
    private val PATH_REGEX = Regex("""([A-Za-z]:\\|\\\\|\.(kt|java|py|js|ts|json|yaml|yml|xml|log|txt|md|apk)\b)""")
    private val STRIP_PUNCT_AND_SPACE = Regex("""[\s\p{P}\p{S}]+""")
    private val TRAILING_MODAL_PARTICLES = Regex("""[吗呢吧啊呀嘛哦哈]+$""")

    internal fun isCleanShortQuickPhrase(raw: String): Boolean {
        val text = raw.trim()
        if (text.length !in MIN_LEN..MAX_LEN) return false
        if (text.contains('\n') || text.contains('\r')) return false
        if (text.contains("```") || text.contains('{') || text.contains('}')) return false
        if (URL_REGEX.containsMatchIn(text)) return false
        if (PATH_REGEX.containsMatchIn(text)) return false
        if (text.startsWith("/") && text.count { it == '/' } >= 2) return false
        return true
    }

    internal fun normalizeForSimilarity(raw: String): String {
        val stripped = STRIP_PUNCT_AND_SPACE.replace(raw.trim().lowercase(), "")
        return TRAILING_MODAL_PARTICLES.replace(stripped, "")
    }

    internal fun areNearDuplicatePhrases(aRaw: String, bRaw: String): Boolean {
        val a = normalizeForSimilarity(aRaw)
        val b = normalizeForSimilarity(bRaw)
        if (a.isEmpty() || b.isEmpty()) return a == b
        if (a == b) return true

        val minLen = minOf(a.length, b.length)
        val maxLen = maxOf(a.length, b.length)
        if (minLen >= 3 && (a.contains(b) || b.contains(a)) && minLen.toDouble() / maxLen >= 0.60) {
            return true
        }
        if (minLen < 4) return false

        if (bigramDice(a, b) >= 0.50) return true
        if (charMultisetDice(a, b) >= 0.65) return true
        return false
    }

    private fun bigramDice(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val countsA = HashMap<String, Int>()
        for (i in 0 until a.length - 1) {
            val bg = a.substring(i, i + 2)
            countsA[bg] = (countsA[bg] ?: 0) + 1
        }
        var overlap = 0
        for (i in 0 until b.length - 1) {
            val bg = b.substring(i, i + 2)
            val c = countsA[bg] ?: 0
            if (c > 0) {
                overlap += 1
                countsA[bg] = c - 1
            }
        }
        return (2.0 * overlap) / ((a.length - 1) + (b.length - 1))
    }

    private fun charMultisetDice(a: String, b: String): Double {
        val countsA = HashMap<Char, Int>()
        for (ch in a) {
            countsA[ch] = (countsA[ch] ?: 0) + 1
        }
        var overlap = 0
        for (ch in b) {
            val c = countsA[ch] ?: 0
            if (c > 0) {
                overlap += 1
                countsA[ch] = c - 1
            }
        }
        return (2.0 * overlap) / (a.length + b.length)
    }

    internal const val AI_REFRESH_MIN_TURN_DELTA = 5
    internal const val AI_REFRESH_MIN_INTERVAL_MS = 10L * 60L * 1000L

    /**
     * Throttles AI quick-phrase refinement so active sessions neither spam the API nor jump
     * chips under the user's thumb on every message:
     * - First refinement runs once a session has >= 2 turns (when idle).
     * - Subsequent refinements require BOTH >= [AI_REFRESH_MIN_TURN_DELTA] new turns AND
     *   >= [AI_REFRESH_MIN_INTERVAL_MS] elapsed since the previous refinement.
     */
    internal fun shouldRefreshAiQuickPhrases(
        turnCount: Int,
        lastRefinedTurnCount: Int?,
        lastRefinedAtMs: Long?,
        nowMs: Long,
        isTurnActive: Boolean
    ): Boolean {
        if (turnCount < 2 || isTurnActive) return false
        if (lastRefinedTurnCount == null || lastRefinedAtMs == null) return true
        val turnDelta = turnCount - lastRefinedTurnCount
        val elapsedMs = nowMs - lastRefinedAtMs
        return turnDelta >= AI_REFRESH_MIN_TURN_DELTA && elapsedMs >= AI_REFRESH_MIN_INTERVAL_MS
    }

    /** At most this many phrases are learned from a session's own history. */
    internal const val MAX_LEARNED = 2

    /**
     * Session-specific slots, shared by the phrases pinned to the session and the suggestions learned from it: each
     * pinned phrase takes one suggestion's place, and with both slots pinned nothing is suggested.
     */
    internal const val SESSION_SLOTS = 2

    /** How many learned suggestions fit beside [pinnedCount] phrases pinned to the session. */
    internal fun learnedSlots(pinnedCount: Int): Int = (SESSION_SLOTS - pinnedCount).coerceIn(0, MAX_LEARNED)

    /**
     * Extracts high-signal short prompts automatically from a session's user turns, at most [max]:
     * clusters near-duplicate phrasing variations and minor typos, selects the highest-frequency
     * (tie-break: most recent, then shorter) variant per cluster, and skips anything matching [exclude].
     */
    internal fun extractAutoLearnedPhrases(
        turns: List<ChatTurn>,
        max: Int = MAX_LEARNED,
        exclude: Set<String> = emptySet()
    ): List<String> {
        if (turns.isEmpty() || max <= 0) return emptyList()

        data class VariantStats(val display: String, var count: Int, var lastIndex: Int)
        class Cluster(
            val variants: LinkedHashMap<String, VariantStats> = LinkedHashMap(),
            var totalCount: Int = 0,
            var lastIndex: Int = -1
        ) {
            fun add(display: String, turnIndex: Int) {
                val key = display.lowercase()
                val existing = variants[key]
                if (existing != null) {
                    existing.count += 1
                    existing.lastIndex = turnIndex
                } else {
                    variants[key] = VariantStats(display = display, count = 1, lastIndex = turnIndex)
                }
                totalCount += 1
                if (turnIndex > lastIndex) lastIndex = turnIndex
            }

            fun bestRepresentative(): String = variants.values
                .sortedWith(
                    compareByDescending<VariantStats> { it.count }
                        .thenByDescending { it.lastIndex }
                        .thenBy { it.display.length }
                )
                .first()
                .display

            fun matches(candidate: String): Boolean =
                variants.values.any { areNearDuplicatePhrases(it.display, candidate) }
        }

        val clusters = ArrayList<Cluster>()
        turns.forEachIndexed { idx, turn ->
            val trimmed = turn.userText.trim()
            if (!isCleanShortQuickPhrase(trimmed)) return@forEachIndexed
            if (exclude.any { areNearDuplicatePhrases(it, trimmed) }) return@forEachIndexed
            val target = clusters.firstOrNull { it.matches(trimmed) }
                ?: Cluster().also { clusters.add(it) }
            target.add(trimmed, idx)
        }
        if (clusters.isEmpty()) return emptyList()

        val repeated = clusters
            .filter { it.totalCount >= 2 }
            .sortedWith(compareByDescending<Cluster> { it.totalCount }.thenByDescending { it.lastIndex })
        val recentSingle = clusters
            .filter { it.totalCount == 1 }
            .sortedByDescending { it.lastIndex }
        return (repeated + recentSingle).take(max).map { it.bestRepresentative() }
    }

    /**
     * Composes the per-session quick-reply bar with the most frequently used session phrases first:
     * 1. Per-session pinned phrases
     * 2. AI-refined / auto-learned phrases from this session (minus [hiddenLearned]) in the session slots the pinned
     *    phrases leave free ([learnedSlots]), so the session's most-used prompts sit on the first screen
     * 3. Global phrases in the user's configured order (removable and reorderable)
     */
    internal fun resolve(
        turns: List<ChatTurn>,
        globalPhrases: List<String>,
        sessionPinnedPhrases: List<String> = emptyList(),
        hiddenLearned: Set<String> = emptySet(),
        aiRefinedLearned: List<String>? = null,
        maxCount: Int = 14
    ): List<ResolvedQuickPhrase> {
        val result = ArrayList<ResolvedQuickPhrase>(maxCount)

        fun addExactIfNew(raw: String, source: QuickPhraseSource) {
            if (result.size >= maxCount) return
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return
            if (result.none { it.text.equals(trimmed, ignoreCase = true) }) {
                result.add(ResolvedQuickPhrase(trimmed, source))
            }
        }

        fun addDistinctIfNew(raw: String, source: QuickPhraseSource) {
            if (result.size >= maxCount) return
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return
            if (result.none { areNearDuplicatePhrases(it.text, trimmed) }) {
                result.add(ResolvedQuickPhrase(trimmed, source))
            }
        }

        sessionPinnedPhrases.forEach { addExactIfNew(it, QuickPhraseSource.SESSION_PINNED) }
        val slots = learnedSlots(result.size)

        // Place session-specific learned phrases ahead of global defaults so frequent prompts
        // are immediately reachable without scrolling past generic defaults.
        val chosen = (sessionPinnedPhrases + globalPhrases).mapTo(HashSet()) { it.trim().lowercase() }
        val exclude = hiddenLearned + chosen
        val aiCandidates = aiRefinedLearned
            .orEmpty()
            .filter { cand ->
                isCleanShortQuickPhrase(cand) && exclude.none { areNearDuplicatePhrases(it, cand) }
            }
            .take(slots)
        val learned = when {
            slots == 0 -> emptyList()
            aiCandidates.isNotEmpty() -> aiCandidates
            else -> extractAutoLearnedPhrases(turns, max = slots, exclude = exclude)
        }
        learned.forEach { addDistinctIfNew(it, QuickPhraseSource.AUTO_LEARNED) }

        globalPhrases.forEach { addExactIfNew(it, QuickPhraseSource.GLOBAL) }

        return result
    }
}
