package com.example.chessoverlay

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedWriter
import java.io.File
import java.util.Locale

/**
 * Runs the bundled Stockfish executable (libstockfish.so in nativeLibraryDir)
 * as a child process and talks UCI over stdin/stdout. 100% offline.
 */
class StockfishEngine(private val context: Context) {

    data class Strength(val full: Boolean, val elo: Int) {
        val key: String
            get() = if (full) "full" else "elo$elo"
    }

    data class Line(val multipv: Int, val cp: Int?, val mate: Int?, val pv: List<String>) {
        /** Centipawn-like score from the side to move; mates mapped to +-100000. */
        val score: Int
            get() = when {
                mate != null -> if (mate > 0) 100000 - mate else -100000 - mate
                else -> cp ?: 0
            }

        fun display(): String = when {
            mate != null -> "#$mate"
            else -> String.format(Locale.US, "%+.1f", (cp ?: 0) / 100.0)
        }
    }

    data class Result(val bestMove: String, val ponder: String?, val lines: List<Line>) {
        /** The MultiPV line whose first move is the chosen best move (falls back to line 1). */
        val bestLine: Line?
            get() = lines.firstOrNull { it.pv.firstOrNull() == bestMove }
                ?: lines.firstOrNull { it.multipv == 1 }
    }

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var readerJob: Job? = null
    private val inbox = Channel<String>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var appliedKey: String? = null

    suspend fun start() = withContext(Dispatchers.IO) {
        lock.withLock { startLocked() }
    }

    private suspend fun startLocked() {
        if (process?.isAlive == true) return
        val bin = File(context.applicationInfo.nativeLibraryDir, "libstockfish.so")
        check(bin.exists()) {
            "libstockfish.so missing in ${bin.parent}. Put it at app/src/main/jniLibs/arm64-v8a/ and rebuild."
        }
        while (inbox.tryReceive().isSuccess) { /* drain */ }
        val p = ProcessBuilder(bin.absolutePath).redirectErrorStream(true).start()
        process = p
        writer = p.outputStream.bufferedWriter()
        val reader = p.inputStream.bufferedReader()
        readerJob = scope.launch {
            try {
                while (true) {
                    val l = reader.readLine() ?: break
                    inbox.trySend(l)
                }
            } catch (_: Exception) {
            }
        }
        appliedKey = null
        send("uci")
        waitFor("uciok", 10_000)
        send("setoption name MultiPV value 3")
        send("setoption name Threads value 2")
        send("setoption name Hash value 32")
        sync()
    }

    private fun send(cmd: String) {
        val w = writer ?: return
        w.write(cmd)
        w.write("\n")
        w.flush()
    }

    private suspend fun waitFor(token: String, timeoutMs: Long): String = withTimeout(timeoutMs) {
        var line: String
        do {
            line = inbox.receive()
        } while (!line.startsWith(token))
        line
    }

    private suspend fun sync() {
        send("isready")
        waitFor("readyok", 10_000)
    }

    private suspend fun applyStrength(s: Strength) {
        if (appliedKey == s.key) return
        when {
            s.full || s.elo > 3190 -> {
                send("setoption name UCI_LimitStrength value false")
                send("setoption name Skill Level value 20")
            }
            s.elo >= 1320 -> {
                send("setoption name Skill Level value 20")
                send("setoption name UCI_LimitStrength value true")
                send("setoption name UCI_Elo value ${s.elo}")
            }
            else -> {
                // Stockfish's UCI_Elo floor is 1320; below that use Skill Level 0..5.
                val skill = ((s.elo - 100) / 1220.0 * 5).toInt().coerceIn(0, 5)
                send("setoption name UCI_LimitStrength value false")
                send("setoption name Skill Level value $skill")
            }
        }
        sync()
        appliedKey = s.key
    }

    /** Returns null if the position has no legal moves. */
    suspend fun analyze(fen: String, strength: Strength, movetimeMs: Int = 150): Result? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                if (process?.isAlive != true) startLocked()
                while (inbox.tryReceive().isSuccess) { /* drop stale output */ }
                applyStrength(strength)
                send("position fen $fen")
                send("go movetime $movetimeMs")
                val lines = HashMap<Int, Line>()
                val bestLine: String
                try {
                    bestLine = withTimeout(movetimeMs + 8_000L) {
                        var l: String
                        while (true) {
                            l = inbox.receive()
                            if (l.startsWith("info") && l.contains(" multipv ") && l.contains(" pv ")) {
                                parseInfo(l)?.let { lines[it.multipv] = it }
                            } else if (l.startsWith("bestmove")) {
                                break
                            }
                        }
                        l
                    }
                } catch (e: TimeoutCancellationException) {
                    killLocked()
                    throw IllegalStateException("Engine timed out; it will restart on next scan")
                }
                val t = bestLine.trim().split(' ')
                val best = t.getOrNull(1)
                if (best == null || best == "(none)" || best.length < 4) return@withLock null
                val ponder = if (t.size >= 4 && t[2] == "ponder") t[3] else null
                Result(best, ponder, lines.values.filter { it.multipv in 1..3 }.sortedBy { it.multipv })
            }
        }

    private fun parseInfo(line: String): Line? {
        if (line.contains("lowerbound") || line.contains("upperbound")) return null
        val t = line.split(' ')
        var mpv = 1
        var cp: Int? = null
        var mate: Int? = null
        var pv: List<String> = emptyList()
        var i = 1
        while (i < t.size) {
            when (t[i]) {
                "multipv" -> {
                    mpv = t.getOrNull(i + 1)?.toIntOrNull() ?: 1
                    i++
                }
                "score" -> {
                    val kind = t.getOrNull(i + 1)
                    val v = t.getOrNull(i + 2)?.toIntOrNull()
                    if (kind == "cp") cp = v else if (kind == "mate") mate = v
                    i += 2
                }
                "pv" -> {
                    pv = t.subList(i + 1, t.size).filter { it.isNotBlank() }
                    i = t.size
                }
            }
            i++
        }
        if (pv.isEmpty() || (cp == null && mate == null)) return null
        return Line(mpv, cp, mate, pv)
    }

    private fun killLocked() {
        runCatching { process?.destroy() }
        process = null
        writer = null
        readerJob?.cancel()
        appliedKey = null
    }

    fun close() {
        runCatching { send("quit") }
        runCatching { process?.destroy() }
        process = null
        scope.cancel()
    }
}
