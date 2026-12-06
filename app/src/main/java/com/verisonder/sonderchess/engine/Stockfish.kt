package com.verisonder.sonderchess.engine

import android.content.Context
import com.verisonder.sonderchess.core.EngineLine
import com.verisonder.sonderchess.core.PositionEval
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * Stockfish running as a child process, spoken to over UCI. The binary is installed as
 * libstockfish.so in the app's native library folder (the only app folder Android lets us run
 * programs from).
 */
class Stockfish private constructor(
    private val process: Process,
) : AutoCloseable {
    private val input = OutputStreamWriter(process.outputStream)
    private val output = BufferedReader(InputStreamReader(process.inputStream))
    private var currentMultiPv = 2

    val isAlive: Boolean
        get() = process.isAlive

    @Synchronized
    private fun send(cmd: String) {
        input.write(cmd)
        input.write("\n")
        input.flush()
    }

    private fun readUntil(
        prefix: String,
        onLine: (String) -> Unit = {},
    ): String {
        while (true) {
            val line = output.readLine() ?: throw IllegalStateException("Stockfish stopped")
            onLine(line)
            if (line.startsWith(prefix)) return line
        }
    }

    private fun handshake(
        threads: Int,
        hashMb: Int,
        multiPv: Int,
    ) {
        send("uci")
        readUntil("uciok")
        send("setoption name Threads value $threads")
        send("setoption name Hash value $hashMb")
        send("setoption name MultiPV value $multiPv")
        currentMultiPv = multiPv
        send("isready")
        readUntil("readyok")
    }

    fun setMultiPv(count: Int) {
        val clamped = count.coerceIn(1, 2)
        if (clamped == currentMultiPv) return
        send("setoption name MultiPV value $clamped")
        currentMultiPv = clamped
    }

    fun newGame() {
        send("ucinewgame")
        send("isready")
        readUntil("readyok")
    }

    /** Ends the search in progress early; [analyse] then returns what it has. */
    fun stop() = send("stop")

    /**
     * Analyses [fen] up to [depth] (and optional [nodes] cap) and returns up to [currentMultiPv]
     * lines, scores from White's side. [onUpdate], if given, hears the lines as they deepen.
     * Blocking: call from a background thread.
     */
    fun analyse(
        fen: String,
        depth: Int,
        nodes: Int = 0,
        earlyDecidedStop: Boolean = false,
        onUpdate: ((PositionEval) -> Unit)? = null,
    ): PositionEval {
        val whiteToMove = sideToMoveIsWhite(fen)
        val sign = if (whiteToMove) 1 else -1
        val maxPv = currentMultiPv
        val lines = arrayOfNulls<EngineLine>(maxPv)
        var reached = 0
        var stoppedEarly = false
        send("position fen $fen")
        send(if (nodes > 0) "go depth $depth nodes $nodes" else "go depth $depth")
        readUntil("bestmove") { line ->
            if (!line.startsWith("info ")) return@readUntil
            val pvIdx = line.indexOf(" pv ")
            if (pvIdx < 0) return@readUntil
            // Skip aspiration-window bounds so we only record exact scores.
            if (line.contains("upperbound") || line.contains("lowerbound")) return@readUntil
            val d = parseIntAfter(line, " depth ") ?: return@readUntil
            val pv = (parseIntAfter(line, " multipv ") ?: 1) - 1
            if (pv !in 0 until maxPv) return@readUntil
            val scoreIdx = line.indexOf(" score ")
            if (scoreIdx < 0) return@readUntil
            val kindStart = scoreIdx + 7
            val isMate = line.startsWith("mate ", kindStart)
            val isCp = !isMate && line.startsWith("cp ", kindStart)
            if (!isMate && !isCp) return@readUntil
            val valStart = kindStart + if (isMate) 5 else 3
            val v = parseIntAt(line, valStart) ?: return@readUntil
            val move = parseTokenAt(line, pvIdx + 4) ?: return@readUntil
            lines[pv] = if (isMate) EngineLine(move, mate = v * sign) else EngineLine(move, cp = v * sign)
            if (d > reached) reached = d
            // Once a position is clearly decided (mate or >= ±11 pawns, where win() is >94% saturated),
            // stop early at depth >= 6 instead of burning the full node budget.
            if (earlyDecidedStop && !stoppedEarly && maxPv == 1 && d >= 6 && (isMate || kotlin.math.abs(v) >= 1100)) {
                stoppedEarly = true
                send("stop")
            }
            if (onUpdate != null) {
                onUpdate.invoke(PositionEval(collectLines(lines), reached))
            }
        }
        return PositionEval(collectLines(lines), reached)
    }

    /**
     * A move for a bot: [skill] 0..20 (Stockfish's Skill Level) or, when [elo] is set, a
     * strength limited to that rating; thinks for [movetimeMs]. Blocking.
     */
    fun bestMove(
        fen: String,
        skill: Int,
        elo: Int?,
        movetimeMs: Int,
    ): String? {
        setMultiPv(1)
        send("setoption name Skill Level value $skill")
        if (elo != null) {
            send("setoption name UCI_LimitStrength value true")
            send("setoption name UCI_Elo value $elo")
        } else {
            send("setoption name UCI_LimitStrength value false")
        }
        send("position fen $fen")
        send("go movetime $movetimeMs")
        return readUntil("bestmove").split(' ').getOrNull(1)?.takeIf { it != "(none)" }
    }

    override fun close() {
        runCatching { send("quit") }
        runCatching { process.waitFor() }
        process.destroy()
    }

    companion object {
        fun binary(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libstockfish.so")

        suspend fun start(
            context: Context,
            threads: Int = defaultThreads(),
            hashMb: Int = 64,
            multiPv: Int = 2,
        ): Stockfish =
            withContext(Dispatchers.IO) {
                val bin = binary(context)
                require(bin.exists()) { "The chess engine is missing from this build." }
                val p = ProcessBuilder(bin.absolutePath).redirectErrorStream(true).start()
                Stockfish(p).also { it.handshake(threads, hashMb, multiPv) }
            }

        /** Leave a core free so the phone stays responsive. */
        fun defaultThreads() = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4)

        /** Parallel 1-thread workers for game analysis: near-linear scaling on multi-core phones. */
        fun defaultWorkers() = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, 7)

        /** Compact per-worker hash (16 MB) for fast init, high L3 cache hit rate, and low RAM. */
        fun defaultWorkerHashMb() = 16

        private fun sideToMoveIsWhite(fen: String): Boolean {
            val sp = fen.indexOf(' ')
            return sp < 0 || sp + 1 >= fen.length || fen[sp + 1] != 'b'
        }

        private fun collectLines(lines: Array<EngineLine?>): List<EngineLine> {
            val out = ArrayList<EngineLine>(lines.size)
            for (l in lines) if (l != null) out.add(l)
            return out
        }

        private fun parseIntAfter(
            line: String,
            key: String,
        ): Int? {
            val i = line.indexOf(key)
            if (i < 0) return null
            return parseIntAt(line, i + key.length)
        }

        private fun parseIntAt(
            line: String,
            start: Int,
        ): Int? {
            if (start >= line.length) return null
            var i = start
            var neg = false
            if (line[i] == '-') {
                neg = true
                i++
            }
            if (i >= line.length || line[i] !in '0'..'9') return null
            var n = 0
            while (i < line.length && line[i] in '0'..'9') {
                n = n * 10 + (line[i] - '0')
                i++
            }
            return if (neg) -n else n
        }

        private fun parseTokenAt(
            line: String,
            start: Int,
        ): String? {
            if (start >= line.length) return null
            var end = start
            while (end < line.length && line[end] != ' ') end++
            return if (end > start) line.substring(start, end) else null
        }
    }
}
