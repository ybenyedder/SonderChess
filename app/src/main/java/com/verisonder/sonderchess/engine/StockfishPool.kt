package com.verisonder.sonderchess.engine

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.ArrayDeque

/**
 * Reusable pool of pre-warmed 1-thread Stockfish 17.1 workers.
 *
 * Starting Stockfish 17.1 loads its embedded NNUE network on every fresh process (~0.5–1.5 s on
 * mobile). Keeping workers warm between game reviews and borrowing them for live side-line
 * exploration eliminates cold-start latency completely, while an idle timer trims the pool back
 * to a single worker after inactivity to keep memory usage low.
 */
object StockfishPool {
    private const val IDLE_TRIM_MS = 90_000L
    private const val IDLE_KEEP = 1

    private val lock = Any()
    private val idle = ArrayDeque<Stockfish>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var trimJob: Job? = null
    private var prewarmJob: Job? = null

    /**
     * Warms up to [count] workers in the background so the first game review or live side-line
     * starts immediately. Safe to call multiple times.
     */
    fun prewarm(
        context: Context,
        count: Int = 2,
    ) {
        val app = context.applicationContext
        val target = count.coerceIn(1, Stockfish.defaultWorkers())
        synchronized(lock) {
            if (idle.size >= target || prewarmJob?.isActive == true) return
            prewarmJob =
                scope.launch {
                    val needed =
                        synchronized(lock) {
                            (target - idle.size).coerceAtLeast(0)
                        }
                    if (needed <= 0) return@launch
                    val spawned =
                        coroutineScope {
                            List(needed) {
                                async(Dispatchers.IO) {
                                    runCatching { startWorker(app) }.getOrNull()
                                }
                            }.awaitAll().filterNotNull()
                        }
                    release(spawned, clean = true)
                }
        }
    }

    /**
     * Acquires [count] ready Stockfish workers: reuses warm idle workers immediately (0 ms) and
     * spawns only the missing ones concurrently.
     */
    suspend fun acquire(
        context: Context,
        count: Int,
    ): List<Stockfish> {
        val app = context.applicationContext
        val target = count.coerceAtLeast(1)
        val ready = ArrayList<Stockfish>(target)
        synchronized(lock) {
            trimJob?.cancel()
            while (ready.size < target && idle.isNotEmpty()) {
                val sf = idle.removeFirst()
                if (sf.isAlive) {
                    ready.add(sf)
                } else {
                    runCatching { sf.close() }
                }
            }
        }
        val missing = target - ready.size
        if (missing <= 0) return ready

        return try {
            val spawned =
                coroutineScope {
                    List(missing) {
                        async(Dispatchers.IO) { startWorker(app) }
                    }.awaitAll()
                }
            ready.addAll(spawned)
            ready
        } catch (e: CancellationException) {
            release(ready, clean = true)
            throw e
        } catch (e: Throwable) {
            release(ready, clean = true)
            throw e
        }
    }

    /** Borrows a single warm worker for live analysis (e.g. ReviewScreen side lines). */
    suspend fun borrowSingle(context: Context): Stockfish = acquire(context, 1).first()

    /** Returns a single worker borrowed via [borrowSingle]. */
    fun returnSingle(
        worker: Stockfish,
        clean: Boolean = true,
    ) {
        release(listOf(worker), clean = clean)
    }

    /**
     * Returns [workers] to the pool when [clean] is true, or closes them immediately if their
     * UCI stream may have been interrupted mid-search.
     */
    fun release(
        workers: List<Stockfish>,
        clean: Boolean = true,
    ) {
        if (workers.isEmpty()) return
        val maxWarm = Stockfish.defaultWorkers()
        val toClose = ArrayList<Stockfish>()
        synchronized(lock) {
            for (sf in workers) {
                if (clean && sf.isAlive && idle.size < maxWarm) {
                    runCatching { sf.setMultiPv(1) }
                        .onSuccess { idle.addLast(sf) }
                        .onFailure { toClose.add(sf) }
                } else {
                    toClose.add(sf)
                }
            }
            scheduleTrimLocked()
        }
        if (toClose.isNotEmpty()) {
            scope.launch {
                for (sf in toClose) runCatching { sf.close() }
            }
        }
    }

    private fun scheduleTrimLocked() {
        trimJob?.cancel()
        if (idle.size <= IDLE_KEEP) return
        trimJob =
            scope.launch {
                delay(IDLE_TRIM_MS)
                val extras = ArrayList<Stockfish>()
                synchronized(lock) {
                    while (idle.size > IDLE_KEEP) {
                        extras.add(idle.removeLast())
                    }
                }
                for (sf in extras) runCatching { sf.close() }
            }
    }

    private suspend fun startWorker(context: Context): Stockfish =
        withContext(Dispatchers.IO) {
            Stockfish.start(
                context = context,
                threads = 1,
                hashMb = Stockfish.defaultWorkerHashMb(),
                multiPv = 1,
            )
        }
}
