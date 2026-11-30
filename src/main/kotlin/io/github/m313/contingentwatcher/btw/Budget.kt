package io.github.m313.contingentwatcher.btw

/**
 * Prioritised context budget for btw: the context pieces (chat turns, diff per
 * file, touched files, editor) compete for a fixed character budget.
 * Order of preference: pieces relevant to the question > recent chat turns >
 * diff > touched files > editor. Kept pieces are returned in their original
 * order so the prompt stays readable. No IDE dependencies (unit-testable).
 * Mirrors src/btw/budget.ts of the VS Code extension.
 */
enum class PieceKind(val order: Int) { CHAT(3), DIFF(2), FILE(1), EDITOR(0) }

data class ContextPiece(
    val kind: PieceKind,
    /** Short label, e.g. "turn 6", "src/app.ts". */
    val label: String,
    val text: String,
    /** Within a kind, higher goes first (e.g. newer chat turns). */
    val rank: Int = 0,
    /** Always relevant (e.g. the editor selection the question is about). */
    val pinned: Boolean = false,
)

data class BudgetedPiece(
    val kind: PieceKind,
    val label: String,
    val text: String,
    /** True if the text was shortened to fit. */
    val clipped: Boolean,
    /** Question relevance score used for ordering (0 = none). */
    val relevance: Int,
)

object Budget {
    /** Below this many remaining characters a shortened piece is not worth adding. */
    private const val MIN_CLIP = 300

    private val STOP: Set<String> = (
        "the and for are but not you your with this that what why how when where which who does did done was were has have had " +
            "can could should would will from into about there here then than them they its it's also just only some any all " +
            "der die das und oder aber nicht ist sind war wie was warum wann wo wer welche welcher mit von für auf aus ein eine " +
            "einen einem einer den dem des zu im in am an ob dass noch nur auch schon mal hier dort bitte gerade jetzt"
        ).split(Regex("\\s+")).toSet()

    private val WORD = Regex("[\\p{L}\\p{N}_$][\\p{L}\\p{N}_$.\\-/]*")

    /** Distinctive words of the question: identifiers, file names, words of 3+ letters minus stop words. */
    fun questionTerms(question: String): List<String> {
        val out = LinkedHashSet<String>()
        for (m in WORD.findAll(question)) {
            val raw = m.value.replace(Regex("[.\\-/]+$"), "")
            val t = raw.lowercase()
            if (t.length < 3 || t in STOP || t.all { it.isDigit() }) continue
            out.add(t)
            // "src/app.ts" → also "app.ts" and "app".
            val base = t.substringAfterLast('/')
            if (base != t && base.length >= 3) out.add(base)
            val stem = base.replace(Regex("\\.[a-z0-9]+$"), "")
            if (stem != base && stem.length >= 3) out.add(stem)
        }
        return out.toList()
    }

    /** How many of the terms occur in the text (case-insensitive); file-name hits count double. */
    fun relevance(terms: List<String>, text: String, label: String = ""): Int {
        if (terms.isEmpty()) return 0
        val hay = text.lowercase()
        val lab = label.lowercase()
        var score = 0
        for (t in terms) {
            if (lab.isNotEmpty() && lab.contains(t)) score += 2 else if (hay.contains(t)) score += 1
        }
        return score
    }

    /** Shortens text to `max` chars, keeping head and tail. */
    fun clip(text: String, max: Int): String {
        if (text.length <= max) return text
        if (max <= 40) return text.take(maxOf(0, max))
        val marker = "\n… [shortened] …\n"
        val keep = max - marker.length
        val head = Math.ceil(keep * 0.65).toInt()
        return text.take(head) + marker + text.takeLast(keep - head)
    }

    /**
     * Picks pieces within `budget` characters. Relevant pieces (pinned or matching
     * question terms) come first, by score; the rest follow by kind and rank. A piece
     * that does not fit is shortened if at least MIN_CLIP characters are left.
     */
    fun budgetPieces(pieces: List<ContextPiece>, question: String, budget: Int): List<BudgetedPiece> {
        val terms = questionTerms(question)
        data class Scored(val p: ContextPiece, val index: Int, val rel: Int)
        val scored = pieces.mapIndexed { i, p -> Scored(p, i, if (p.pinned) 1000 else relevance(terms, p.text, p.label)) }
        val order = scored.sortedWith(
            compareByDescending<Scored> { if (it.rel > 0) 1 else 0 }
                .thenByDescending { it.rel }
                .thenByDescending { it.p.kind.order }
                .thenByDescending { it.p.rank }
                .thenBy { it.index },
        )
        var left = maxOf(0, budget)
        val kept = sortedMapOf<Int, BudgetedPiece>()
        for ((p, index, rel) in order) {
            if (p.text.isEmpty()) continue
            if (p.text.length <= left) {
                kept[index] = BudgetedPiece(p.kind, p.label, p.text, false, rel)
                left -= p.text.length
            } else if (left >= MIN_CLIP) {
                val text = clip(p.text, left)
                kept[index] = BudgetedPiece(p.kind, p.label, text, true, rel)
                left -= text.length
            }
        }
        return kept.values.toList()
    }
}
