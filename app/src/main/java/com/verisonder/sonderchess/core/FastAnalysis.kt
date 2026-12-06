package com.verisonder.sonderchess.core

import kotlin.math.abs

/**
 * Speed/accuracy presets for game analysis.
 *
 * Each preset caps both depth and nodes per position so complex middlegames never stall a worker,
 * while opening book positions use an express budget since their label is already known.
 */
enum class AnalysisPreset(
    val depth: Int,
    val label: String,
    val maxNodes: Int,
    val bookDepth: Int,
    val bookNodes: Int,
    val pass2Nodes: Int,
) {
    Instant(
        depth = 11,
        label = "Instant",
        maxNodes = 28_000,
        bookDepth = 7,
        bookNodes = 4_000,
        pass2Nodes = 20_000,
    ),
    Fast(
        depth = 14,
        label = "Fast",
        maxNodes = 75_000,
        bookDepth = 8,
        bookNodes = 6_000,
        pass2Nodes = 45_000,
    ),
    Deep(
        depth = 18,
        label = "Deep",
        maxNodes = 220_000,
        bookDepth = 10,
        bookNodes = 12_000,
        pass2Nodes = 120_000,
    ),
    ;

    companion object {
        fun fromDepth(depth: Int): AnalysisPreset =
            when {
                depth <= 12 -> Instant
                depth <= 16 -> Fast
                else -> Deep
            }
    }
}

/**
 * Precomputed execution plan for analysing all positions of a game as fast as possible.
 */
data class AnalysisPlan(
    /** Last position index that is still inside the opening book (-1 if none). */
    val lastBookPos: Int,
    /** Positions with no legal moves (checkmate / stalemate). */
    val terminal: BooleanArray,
    /** Positions with exactly 1 legal move (deduced in 0 ms from the next position). */
    val forced: BooleanArray,
    /** Canonical position index for each position (deduplicates repetitions/transpositions). */
    val canonical: IntArray,
    /** All positions sharing the same canonical key, keyed by canonical index. */
    val duplicates: Map<Int, List<Int>>,
    /** Reverse-ordered contiguous micro-batches scheduled longest-first for work-stealing. */
    val batches: List<IntArray>,
    /** Total unique positions that actually need engine evaluation in Pass 1. */
    val uniqueWorkCount: Int,
)

/**
 * Pure-Kotlin planning and post-processing helpers for ultra-fast parallel Chess.com-style analysis.
 */
object FastAnalysis {
    /**
     * Transposition key: first 4 FEN fields (board, side to move, castling rights, en-passant).
     * Halfmove/fullmove clocks don't affect the evaluation unless near 50-move draw.
     */
    fun fenKey(fen: String): String {
        var spaces = 0
        for (i in fen.indices) {
            if (fen[i] == ' ') {
                spaces++
                if (spaces == 4) return fen.substring(0, i)
            }
        }
        return fen
    }

    /**
     * Index of the last position still in [book] (following the same consecutive-book rule as
     * [Classifier.review]), or -1 if the first move already leaves the book.
     */
    fun lastBookPosition(
        positions: List<Position>,
        book: OpeningBook,
    ): Int {
        var last = -1
        for (i in 1 until positions.size) {
            if (book.lookup(positions[i]) != null) {
                last = i
            } else {
                break
            }
        }
        return last
    }

    /** Marks positions with exactly one legal move (excluding the final position). */
    fun forcedMoves(positions: List<Position>): BooleanArray {
        val out = BooleanArray(positions.size)
        for (i in 0 until positions.lastIndex) {
            if (positions[i].legalMoves().size == 1) out[i] = true
        }
        return out
    }

    /**
     * Splits [indices] (sorted ascending) into contiguous reverse-ordered batches for dynamic
     * work-stealing across [workerCount] workers.
     *
     * Contiguous reverse batches let each worker reuse Stockfish's transposition table from ply
     * `k+1` to `k`, while creating ~2 batches per worker eliminates straggler tail latency when
     * one part of the game is much sharper than another. Batches near the middlegame are placed
     * first (LPT scheduling) so slow batches never land at the tail.
     */
    fun reverseBatches(
        indices: IntArray,
        workerCount: Int,
    ): List<IntArray> {
        if (indices.isEmpty()) return emptyList()
        val w = workerCount.coerceAtLeast(1)
        val targetBatches = (w * 2).coerceAtLeast(1)
        val batchSize = ((indices.size + targetBatches - 1) / targetBatches).coerceIn(8, 24)
        val batches = ArrayList<IntArray>((indices.size + batchSize - 1) / batchSize)
        var start = 0
        while (start < indices.size) {
            val end = minOf(start + batchSize, indices.size)
            val batch = IntArray(end - start) { j -> indices[end - 1 - j] }
            batches.add(batch)
            start = end
        }
        // Dispatch middlegame batches first (typically highest branching factor), endgames/openings last.
        val midPly = (indices.first() + indices.last()) / 2
        batches.sortBy { abs(it[it.size / 2] - midPly) }
        return batches
    }

    /** Builds the complete Pass-1 analysis plan for [positions]. */
    fun buildPlan(
        positions: List<Position>,
        book: OpeningBook,
        workerCount: Int,
    ): AnalysisPlan {
        val n = positions.size
        val lastBook = lastBookPosition(positions, book)
        val terminal = BooleanArray(n)
        val forced = BooleanArray(n)
        val canonical = IntArray(n) { it }
        val seen = HashMap<String, Int>(n)
        val duplicates = HashMap<Int, MutableList<Int>>()
        val toEval = ArrayList<Int>(n)

        for (i in 0 until n) {
            val legal = positions[i].legalMoves()
            if (legal.isEmpty()) {
                terminal[i] = true
                continue
            }
            if (i < n - 1 && legal.size == 1) {
                forced[i] = true
                continue
            }
            val key = fenKey(positions[i].fen())
            val existing = seen[key]
            if (existing != null) {
                canonical[i] = existing
                duplicates.getOrPut(existing) { mutableListOf() }.add(i)
            } else {
                seen[key] = i
                toEval.add(i)
            }
        }

        val uniqueIndices = IntArray(toEval.size) { toEval[it] }
        return AnalysisPlan(
            lastBookPos = lastBook,
            terminal = terminal,
            forced = forced,
            canonical = canonical,
            duplicates = duplicates,
            batches = reverseBatches(uniqueIndices, workerCount),
            uniqueWorkCount = uniqueIndices.size,
        )
    }

    /**
     * Fills evaluations for forced-move positions (0 ms) by propagating the evaluation of the
     * unique resulting position backwards.
     */
    fun fillForcedMoves(
        positions: List<Position>,
        forced: BooleanArray,
        evals: Array<PositionEval?>,
    ) {
        for (i in positions.lastIndex - 1 downTo 0) {
            if (!forced[i]) continue
            val onlyMove = positions[i].legalMoves().firstOrNull() ?: continue
            val next = evals[i + 1]
            val nextLine = next?.lines?.firstOrNull()
            val line =
                when {
                    nextLine != null -> {
                        val mate =
                            nextLine.mate?.let { m ->
                                // Stepping back 1 ply increases distance to mate by 1 ply (half-move).
                                if (m > 0) m + 1 else m - 1
                            }
                        EngineLine(onlyMove.uci, cp = nextLine.cp, mate = mate)
                    }
                    positions[i + 1].isCheckmate() -> {
                        val whiteDelivered = positions[i].white
                        EngineLine(onlyMove.uci, mate = if (whiteDelivered) 1 else -1)
                    }
                    else -> EngineLine(onlyMove.uci, cp = 0)
                }
            evals[i] = PositionEval(listOf(line), depth = next?.depth ?: 0)
        }
    }

    /**
     * Returns position indices that could possibly be classified as [Label.Great] and therefore
     * need a second engine line (`MultiPV = 2`).
     *
     * Mirrors the exact preconditions of [Classifier.review] so Pass 1 (`MultiPV = 1`) + Pass 2
     * (selective `MultiPV = 2`) produces 100% identical move labels to running `MultiPV = 2` on
     * every position, while skipping ~85–90% of MultiPV=2 work.
     */
    fun greatMoveCandidates(
        game: Game,
        positions: List<Position>,
        evals: List<PositionEval>,
        book: OpeningBook = OpeningBook.EMPTY,
    ): List<Int> {
        val candidates = ArrayList<Int>()
        var inBook = true
        for (i in game.moves.indices) {
            val before = positions[i]
            val after = positions[i + 1]
            val bookHit = if (inBook) book.lookup(after) else null
            if (bookHit == null) inBook = false
            if (bookHit != null) continue

            val lines = evals[i].lines
            if (lines.size >= 2 || lines.isEmpty()) continue
            val m = game.moves[i]
            val bestUci = lines[0].move
            if (m.uci != bestUci || after.isCheckmate()) continue

            val me = before.white
            val sg = if (me) 1 else -1
            val scoreBefore = lines[0].score
            val scoreAfter =
                when {
                    evals[i + 1].lines.isNotEmpty() -> evals[i + 1].lines[0].score
                    after.isCheckmate() -> if (after.white) -10000 else 10000
                    else -> 0
                }
            val wb = Classifier.win(sg * scoreBefore)
            val wa = Classifier.win(sg * scoreAfter)
            if (wb >= 0.90 || wa <= 0.4) continue

            val matBefore = before.material(me) - before.material(!me)
            if (before.isCapture(m) && matBefore < 0) continue

            // If it already qualifies as Brilliant, Classifier.review assigns Brilliant before Great.
            val loss = (wb - wa).coerceAtLeast(0.0)
            val took = if (before.isCapture(m)) Piece.value(abs(before[m.to]).let { if (it == 0) Piece.PAWN else it }) else 0
            val hangAfter = after.hanging(me)
            val hangBefore = before.passTurn().hanging(me)
            val hangPrev = if (i >= 1) positions[i - 1].hanging(me) else 0
            val sac = hangAfter > took && hangAfter >= 2 && (hangAfter > hangBefore || hangAfter > hangPrev)
            if (loss <= 0.05 && sac && wa >= 0.5) continue

            // Only positions with at least 2 legal moves can have a second engine line.
            if (before.legalMoves().size < 2) continue

            candidates.add(i)
        }
        return candidates
    }
}
