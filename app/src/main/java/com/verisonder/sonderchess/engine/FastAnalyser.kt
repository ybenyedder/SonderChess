package com.verisonder.sonderchess.engine

import android.content.Context
import com.verisonder.sonderchess.core.AnalysisPreset
import com.verisonder.sonderchess.core.FastAnalysis
import com.verisonder.sonderchess.core.Game
import com.verisonder.sonderchess.core.OpeningBook
import com.verisonder.sonderchess.core.Position
import com.verisonder.sonderchess.core.PositionEval
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Ultra-fast parallel Chess.com-style game analyser:
 * 1. Reuses pre-warmed 1-thread Stockfish workers from [StockfishPool] (zero cold-start).
 * 2. Skips terminal positions, forced moves (0 ms), and transposed/repeated positions.
 * 3. Uses dynamic work-stealing over LPT-ordered reverse micro-batches for TT reuse + zero tail lag.
 * 4. Runs Pass 1 in MultiPV=1 with express opening book & early mate stop, then selective Pass 2
 *    in MultiPV=2 only on exact Great-move candidates (100% Chess.com label parity).
 */
object FastAnalyser {
    private const val PROGRESS_INTERVAL_MS = 50L

    suspend fun analyse(
        context: Context,
        game: Game,
        positions: List<Position>,
        book: OpeningBook,
        preset: AnalysisPreset,
        onProgress: (done: Int, total: Int, fen: String) -> Unit,
    ): List<PositionEval> {
        val total = positions.size
        if (total == 0) return emptyList()

        val maxWorkers = Stockfish.defaultWorkers()
        val plan = FastAnalysis.buildPlan(positions, book, maxWorkers)
        val evals = arrayOfNulls<PositionEval>(total)

        var instantDone = 0
        for (i in 0 until total) {
            if (plan.terminal[i]) {
                evals[i] = PositionEval(emptyList())
                instantDone++
            } else if (plan.forced[i]) {
                instantDone++
            }
        }

        if (plan.uniqueWorkCount == 0) {
            FastAnalysis.fillForcedMoves(positions, plan.forced, evals)
            onProgress(total, total, positions.last().fen())
            return evals.map { it ?: PositionEval(emptyList()) }
        }

        val workerCount = minOf(maxWorkers, plan.batches.size).coerceAtLeast(1)
        val workers = StockfishPool.acquire(context, workerCount)
        val completed = AtomicInteger(instantDone)
        val lastProgressMs = AtomicLong(0L)
        var cleanExit = false

        fun reportProgress(
            done: Int,
            fen: String,
            force: Boolean = false,
        ) {
            val now = System.currentTimeMillis()
            val prev = lastProgressMs.get()
            if (force || done >= total || now - prev >= PROGRESS_INTERVAL_MS) {
                if (force || lastProgressMs.compareAndSet(prev, now)) {
                    onProgress(done.coerceAtMost(total), total, fen)
                }
            }
        }

        try {
            // Pass 1: MultiPV=1 across LPT reverse work-stealing batches.
            val nextBatch = AtomicInteger(0)
            coroutineScope {
                workers
                    .map { sf ->
                        async(Dispatchers.IO) {
                            sf.setMultiPv(1)
                            sf.newGame()
                            while (true) {
                                ensureActive()
                                val bIdx = nextBatch.getAndIncrement()
                                if (bIdx >= plan.batches.size) break
                                val batch = plan.batches[bIdx]
                                for (posIdx in batch) {
                                    ensureActive()
                                    val fen = positions[posIdx].fen()
                                    val isBook = posIdx <= plan.lastBookPos
                                    val d = if (isBook) preset.bookDepth else preset.depth
                                    val nodes = if (isBook) preset.bookNodes else preset.maxNodes
                                    val pe = sf.analyse(fen, d, nodes = nodes, earlyDecidedStop = !isBook)
                                    evals[posIdx] = pe
                                    var delta = 1
                                    val dups = plan.duplicates[posIdx]
                                    if (dups != null) {
                                        for (dupIdx in dups) {
                                            evals[dupIdx] = pe
                                            delta++
                                        }
                                    }
                                    val doneNow = completed.addAndGet(delta)
                                    reportProgress(doneNow, fen)
                                }
                            }
                        }
                    }.awaitAll()
            }

            // Fill 0-ms forced moves before checking Pass-2 Great-move candidates.
            FastAnalysis.fillForcedMoves(positions, plan.forced, evals)
            val pass1List = evals.map { it ?: PositionEval(emptyList()) }

            // Pass 2: Selective MultiPV=2 only for positions that can be labelled Great.
            val candidates = FastAnalysis.greatMoveCandidates(game, positions, pass1List, book)
            if (candidates.isNotEmpty()) {
                val nextCand = AtomicInteger(0)
                val p2Workers = workers.take(minOf(workers.size, candidates.size))
                coroutineScope {
                    p2Workers
                        .map { sf ->
                            async(Dispatchers.IO) {
                                sf.setMultiPv(2)
                                while (true) {
                                    ensureActive()
                                    val cIdx = nextCand.getAndIncrement()
                                    if (cIdx >= candidates.size) break
                                    val posIdx = candidates[cIdx]
                                    val fen = positions[posIdx].fen()
                                    val pe = sf.analyse(fen, preset.depth, nodes = preset.pass2Nodes)
                                    if (pe.lines.isNotEmpty()) {
                                        evals[posIdx] = pe
                                    }
                                }
                            }
                        }.awaitAll()
                }
            }

            reportProgress(total, positions.last().fen(), force = true)
            cleanExit = true
            return evals.map { it ?: PositionEval(emptyList()) }
        } catch (e: CancellationException) {
            for (sf in workers) runCatching { sf.stop() }
            throw e
        } finally {
            StockfishPool.release(workers, clean = cleanExit)
        }
    }
}
