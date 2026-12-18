package com.example.chessoverlay

import android.graphics.Bitmap
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/* ------------------------------------------------------------------------- */
/* FEN helpers                                                               */
/* ------------------------------------------------------------------------- */

object FenUtil {
    /** board[rank][file]; rank 0 = rank "1". ' ' = empty. */
    fun parse(fen: String): Array<CharArray> {
        val b = Array(8) { CharArray(8) { ' ' } }
        val rows = fen.substringBefore(' ').split('/')
        for (i in 0 until 8) {
            var f = 0
            for (c in rows[i]) {
                if (c.isDigit()) f += c.digitToInt() else {
                    b[7 - i][f] = c
                    f++
                }
            }
        }
        return b
    }

    fun squareName(file: Int, rank: Int): String = "${'a' + file}${rank + 1}"

    /** Set of (rank*8+file) occupied by pieces of the given colour. */
    fun occupancy(fen: String, white: Boolean): Set<Int> {
        val b = parse(fen)
        val out = HashSet<Int>()
        for (r in 0 until 8) for (f in 0 until 8) {
            val c = b[r][f]
            if (c != ' ' && c.isUpperCase() == white) out.add(r * 8 + f)
        }
        return out
    }

    /**
     * Last opponent move guessed by diffing piece colours between two scans.
     * Only returns a result for the clean case (exactly one vacated + one newly
     * occupied square); returns null for captures/castling/ambiguous cases.
     */
    fun inferOpponentMove(prevFen: String, curFen: String, userWhite: Boolean): Pair<String, String>? {
        val prev = occupancy(prevFen, !userWhite)
        val cur = occupancy(curFen, !userWhite)
        val from = prev - cur
        val to = cur - prev
        if (from.size != 1 || to.size != 1) return null
        val f = from.first()
        val t = to.first()
        return squareName(f % 8, f / 8) to squareName(t % 8, t / 8)
    }

    /** Simplified SAN (no disambiguation / check marks), enough for the badge. */
    fun san(fen: String, uci: String): String {
        if (uci.length < 4) return uci
        val b = parse(fen)
        val ff = uci[0] - 'a'
        val fr = uci[1] - '1'
        val tf = uci[2] - 'a'
        val tr = uci[3] - '1'
        if (ff !in 0..7 || fr !in 0..7 || tf !in 0..7 || tr !in 0..7) return uci
        val piece = b[fr][ff]
        if (piece == ' ') return uci
        val up = piece.uppercaseChar()
        val to = uci.substring(2, 4)
        if (up == 'K' && abs(tf - ff) == 2) return if (tf > ff) "O-O" else "O-O-O"
        val capture = b[tr][tf] != ' ' || (up == 'P' && ff != tf)
        val promo = if (uci.length >= 5) "=${uci[4].uppercaseChar()}" else ""
        return if (up == 'P') {
            (if (capture) "${uci[0]}x$to" else to) + promo
        } else {
            "$up${if (capture) "x" else ""}$to"
        }
    }
}

/* ------------------------------------------------------------------------- */
/* Square matching interface                                                 */
/* ------------------------------------------------------------------------- */

/**
 * Plug-in point for the offline square matcher.
 * Implement this to swap in e.g. a TFLite classifier later.
 */
interface SquareClassifier {
    val isReady: Boolean

    /**
     * @param square ARGB pixels of one square, size*size, row-major.
     * @return FEN piece letter (PNBRQKpnbrqk) or null if the square is empty.
     */
    fun classify(square: IntArray, size: Int): Char?

    /**
     * Optional: per-piece match scores (higher = better) for a NON-empty square,
     * null if empty. Used to repair king counts / pawns on back ranks.
     */
    fun scores(square: IntArray, size: Int): Map<Char, Float>? = null

    /** Learn from labelled samples (FEN letter -> squares). Default: no-op. */
    fun learn(samples: Map<Char, List<IntArray>>, size: Int): Boolean = false
}

/** Edge map of one square (background-colour independent). */
class SquareFeatures(
    val mask: BooleanArray,
    val dil: BooleanArray,
    val count: Int,
    val lum: Float
)

object FeatureExtractor {
    const val N = 24
    private const val EDGE_MIN = 16f
    private const val EDGE_REL = 0.30f
    private const val CORNER = 6 // ignore top-left / bottom-right: chess.com draws coordinates there

    fun extract(px: IntArray): SquareFeatures {
        val l = FloatArray(N * N) {
            val c = px[it]
            0.299f * ((c shr 16) and 0xFF) + 0.587f * ((c shr 8) and 0xFF) + 0.114f * (c and 0xFF)
        }
        val g = FloatArray(N * N)
        var maxG = 0f
        for (y in 1 until N - 1) for (x in 1 until N - 1) {
            if ((x < CORNER && y < CORNER) || (x >= N - CORNER && y >= N - CORNER)) continue
            val gx = l[y * N + x + 1] - l[y * N + x - 1]
            val gy = l[(y + 1) * N + x] - l[(y - 1) * N + x]
            val m = sqrt(gx * gx + gy * gy)
            g[y * N + x] = m
            if (m > maxG) maxG = m
        }
        val thr = max(EDGE_MIN, EDGE_REL * maxG)
        val mask = BooleanArray(N * N)
        var count = 0
        var minX = N
        var maxX = -1
        var minY = N
        var maxY = -1
        for (i in 0 until N * N) {
            if (g[i] > 0f && g[i] >= thr) {
                mask[i] = true
                count++
                val x = i % N
                val y = i / N
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        var lum = 128f
        if (count > 0) {
            // brightness of the piece body (centre of its bounding box): white vs black piece
            val x0 = minX + ((maxX - minX) * 0.35f).toInt()
            val x1 = minX + ((maxX - minX) * 0.65f).toInt()
            val y0 = minY + ((maxY - minY) * 0.35f).toInt()
            val y1 = minY + ((maxY - minY) * 0.65f).toInt()
            var sum = 0f
            var n = 0
            for (y in y0..y1) for (x in x0..x1) {
                sum += l[y * N + x]
                n++
            }
            if (n > 0) lum = sum / n
        }
        return SquareFeatures(mask, dilate(mask), count, lum)
    }

    private fun dilate(m: BooleanArray): BooleanArray {
        val out = BooleanArray(m.size)
        for (y in 0 until N) for (x in 0 until N) {
            if (!m[y * N + x]) continue
            for (dy in -1..1) for (dx in -1..1) {
                val nx = x + dx
                val ny = y + dy
                if (nx in 0 until N && ny in 0 until N) out[ny * N + nx] = true
            }
        }
        return out
    }
}

/**
 * Default matcher. Learns the piece silhouettes (edge maps) from the standard
 * starting position, keeping one template per sample so both light-square and
 * dark-square looks are stored. Matching is tolerant to 1px shifts and does
 * not depend on the square colour (works for chess.com's cream/green boards).
 */
class TemplateSquareClassifier(private val prefs: Prefs) : SquareClassifier {

    private class Template(val mask: BooleanArray, val dil: BooleanArray, val count: Int, val lum: Float)

    private var templates: Map<Char, List<Template>> = load()
    private var whiteLum = 200f
    private var blackLum = 50f

    init {
        computeLums()
    }

    override val isReady: Boolean
        get() = templates.size == 12

    override fun classify(square: IntArray, size: Int): Char? =
        scores(square, size)?.maxByOrNull { it.value }?.key

    override fun scores(square: IntArray, size: Int): Map<Char, Float>? {
        if (size != FeatureExtractor.N || !isReady) return null
        val f = FeatureExtractor.extract(square)
        if (f.count < EMPTY_EDGES) return null
        val white = abs(f.lum - whiteLum) <= abs(f.lum - blackLum)
        val out = HashMap<Char, Float>()
        for ((p, list) in templates) {
            var best = 0f
            for (t in list) {
                val s = similarity(f, t)
                if (s > best) best = s
            }
            if (p.isUpperCase() != white) best -= 0.5f // wrong colour: strongly discouraged
            out[p] = best
        }
        return out
    }

    private fun similarity(o: SquareFeatures, t: Template): Float {
        var a = 0
        var b = 0
        for (i in o.mask.indices) {
            if (o.mask[i] && t.dil[i]) a++
            if (t.mask[i] && o.dil[i]) b++
        }
        return 0.6f * a / o.count + 0.4f * b / t.count
    }

    override fun learn(samples: Map<Char, List<IntArray>>, size: Int): Boolean {
        if (size != FeatureExtractor.N) return false
        val out = HashMap<Char, List<Template>>()
        for (p in "PNBRQKpnbrqk") {
            val list = samples[p] ?: return false
            val ts = list.map { FeatureExtractor.extract(it) }
                .filter { it.count >= EMPTY_EDGES }
                .map { Template(it.mask, it.dil, it.count, it.lum) }
            if (ts.isEmpty()) return false
            out[p] = ts
        }
        templates = out
        computeLums()
        save()
        return true
    }

    private fun computeLums() {
        val w = templates.filterKeys { it.isUpperCase() }.values.flatten().map { it.lum }
        val b = templates.filterKeys { it.isLowerCase() }.values.flatten().map { it.lum }
        if (w.isNotEmpty()) whiteLum = w.average().toFloat()
        if (b.isNotEmpty()) blackLum = b.average().toFloat()
    }

    private fun save() {
        val sb = StringBuilder()
        for ((p, list) in templates) {
            for (t in list) {
                sb.append(p).append('|').append(t.lum).append('|')
                for (v in t.mask) sb.append(if (v) '1' else '0')
                sb.append('\n')
            }
        }
        prefs.templates = sb.toString()
    }

    private fun load(): Map<Char, List<Template>> {
        val s = prefs.templates ?: return emptyMap()
        val out = HashMap<Char, MutableList<Template>>()
        for (line in s.lines()) {
            val parts = line.split('|')
            if (parts.size != 3 || parts[0].length != 1) continue
            val lum = parts[1].toFloatOrNull() ?: continue
            val bits = parts[2]
            if (bits.length != FeatureExtractor.N * FeatureExtractor.N) continue
            val mask = BooleanArray(bits.length) { bits[it] == '1' }
            val count = mask.count { it }
            if (count == 0) continue
            // dilation is recomputed through a throw-away feature object
            out.getOrPut(parts[0][0]) { ArrayList() }.add(Template(mask, dilateMask(mask), count, lum))
        }
        return out
    }

    private fun dilateMask(m: BooleanArray): BooleanArray {
        val n = FeatureExtractor.N
        val out = BooleanArray(m.size)
        for (y in 0 until n) for (x in 0 until n) {
            if (!m[y * n + x]) continue
            for (dy in -1..1) for (dx in -1..1) {
                val nx = x + dx
                val ny = y + dy
                if (nx in 0 until n && ny in 0 until n) out[ny * n + nx] = true
            }
        }
        return out
    }

    companion object {
        /** Fewer edge pixels than this = empty square (ignores coordinates, move dots). */
        private const val EMPTY_EDGES = 28
    }
}

/* ------------------------------------------------------------------------- */
/* Recognizer                                                                */
/* ------------------------------------------------------------------------- */

class BoardRecognizer(private val classifier: SquareClassifier) {

    /** Human-readable dump of the last read (shown on the card when reading fails). */
    var lastDebug: String = ""
        private set

    val isReady: Boolean
        get() = classifier.isReady

    /** Crop to the calibrated board, split into 8x8, classify, build a FEN. */
    fun recognize(shot: Bitmap, board: RectF, whiteAtBottom: Boolean, sideToMove: Char): String? {
        val squares = extractSquares(shot, board)
        if (squares == null) {
            lastDebug = "Board box is too small or off-screen"
            return null
        }
        val n = FeatureExtractor.N
        val grid = Array(8) { CharArray(8) { ' ' } }
        val sc = Array(8) { arrayOfNulls<Map<Char, Float>>(8) }
        for (row in 0 until 8) for (col in 0 until 8) {
            val (rank, file) = toRankFile(row, col, whiteAtBottom)
            val s = classifier.scores(squares[row * 8 + col], n)
            sc[rank][file] = s
            grid[rank][file] = s?.maxByOrNull { it.value }?.key
                ?: classifier.classify(squares[row * 8 + col], n) ?: ' '
        }
        val before = counts(grid)
        val ok = repair(grid, sc)
        lastDebug = "read K=${before.first} k=${before.second}" + (if (ok) "" else " (kings missing)") +
                "\n" + dump(grid)
        if (!ok) return null
        return buildFen(grid, sideToMove)
    }

    /** Learn piece templates; the standard start position must be on screen. */
    fun learnFromStart(shot: Bitmap, board: RectF, whiteAtBottom: Boolean): Boolean {
        val squares = extractSquares(shot, board) ?: return false
        val samples = HashMap<Char, MutableList<IntArray>>()
        for (row in 0 until 8) for (col in 0 until 8) {
            val (rank, file) = toRankFile(row, col, whiteAtBottom)
            val p = startPiece(rank, file) ?: continue
            samples.getOrPut(p) { ArrayList() }.add(squares[row * 8 + col])
        }
        return classifier.learn(samples, FeatureExtractor.N)
    }

    private fun counts(grid: Array<CharArray>): Pair<Int, Int> {
        var wk = 0
        var bk = 0
        for (r in 0 until 8) for (f in 0 until 8) {
            if (grid[r][f] == 'K') wk++
            if (grid[r][f] == 'k') bk++
        }
        return wk to bk
    }

    private fun dump(grid: Array<CharArray>): String {
        val sb = StringBuilder()
        for (r in 7 downTo 0) {
            for (f in 0 until 8) sb.append(if (grid[r][f] == ' ') '.' else grid[r][f])
            if (r > 0) sb.append('\n')
        }
        return sb.toString()
    }

    private fun bestNon(s: Map<Char, Float>?, white: Boolean, excl: String): Char? =
        s?.filter { it.key.isUpperCase() == white && excl.indexOf(it.key) < 0 }
            ?.maxByOrNull { it.value }?.key

    /** Force exactly one king per side and no pawns on the back ranks, using match scores. */
    private fun repair(grid: Array<CharArray>, sc: Array<Array<Map<Char, Float>?>>): Boolean {
        for (white in listOf(true, false)) {
            val king = if (white) 'K' else 'k'
            val spots = ArrayList<Pair<Int, Int>>()
            for (r in 0 until 8) for (f in 0 until 8) if (grid[r][f] == king) spots.add(r to f)
            if (spots.isEmpty()) {
                var br = -1
                var bf = -1
                var bs = -Float.MAX_VALUE
                for (r in 0 until 8) for (f in 0 until 8) {
                    val c = grid[r][f]
                    val s = sc[r][f]
                    if (c == ' ' || c.isUpperCase() != white || s == null) continue
                    val v = s[king] ?: continue
                    if (v > bs) {
                        bs = v
                        br = r
                        bf = f
                    }
                }
                if (br < 0) return false
                grid[br][bf] = king
            } else if (spots.size > 1) {
                val keep = spots.maxByOrNull { sc[it.first][it.second]?.get(king) ?: -1f }!!
                for (p in spots) {
                    if (p == keep) continue
                    grid[p.first][p.second] = bestNon(sc[p.first][p.second], white, "Kk") ?: return false
                }
            }
        }
        for (r in intArrayOf(0, 7)) for (f in 0 until 8) {
            val c = grid[r][f]
            if (c == 'P' || c == 'p') {
                grid[r][f] = bestNon(sc[r][f], c == 'P', "PpKk") ?: return false
            }
        }
        return true
    }

    private fun startPiece(rank: Int, file: Int): Char? = when (rank) {
        0 -> "RNBQKBNR"[file]
        1 -> 'P'
        6 -> 'p'
        7 -> "rnbqkbnr"[file]
        else -> null
    }

    /** Image grid (row from top, col from left) -> (rank 0..7, file 0..7). */
    private fun toRankFile(row: Int, col: Int, whiteAtBottom: Boolean): Pair<Int, Int> =
        if (whiteAtBottom) (7 - row) to col else row to (7 - col)

    private fun extractSquares(shot: Bitmap, board: RectF): Array<IntArray>? {
        val l = board.left.toInt().coerceIn(0, shot.width - 1)
        val t = board.top.toInt().coerceIn(0, shot.height - 1)
        val w = board.width().toInt().coerceAtMost(shot.width - l)
        val h = board.height().toInt().coerceAtMost(shot.height - t)
        if (w < 64 || h < 64) return null
        val crop = Bitmap.createBitmap(shot, l, t, w, h)
        val grid = scaleTo(crop, FeatureExtractor.N * 8)
        if (crop !== shot && crop !== grid) crop.recycle()
        val n = FeatureExtractor.N
        val out = Array(64) { IntArray(n * n) }
        for (row in 0 until 8) for (col in 0 until 8) {
            grid.getPixels(out[row * 8 + col], 0, n, col * n, row * n, n, n)
        }
        grid.recycle()
        return out
    }

    /** Repeated halving then final scale -> far less aliasing than one big jump. */
    private fun scaleTo(src: Bitmap, size: Int): Bitmap {
        var cur = src
        while (cur.width >= size * 2 && cur.height >= size * 2) {
            val next = Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true)
            if (cur !== src && next !== cur) cur.recycle()
            cur = next
        }
        val out = Bitmap.createScaledBitmap(cur, size, size, true)
        if (cur !== src && cur !== out) cur.recycle()
        return out
    }

    private fun buildFen(grid: Array<CharArray>, sideToMove: Char): String? {
        val sb = StringBuilder()
        for (r in 7 downTo 0) {
            var empty = 0
            for (f in 0 until 8) {
                val c = grid[r][f]
                if (c == ' ') empty++ else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(c)
                }
            }
            if (empty > 0) sb.append(empty)
            if (r > 0) sb.append('/')
        }
        val castle = StringBuilder()
        if (grid[0][4] == 'K') {
            if (grid[0][7] == 'R') castle.append('K')
            if (grid[0][0] == 'R') castle.append('Q')
        }
        if (grid[7][4] == 'k') {
            if (grid[7][7] == 'r') castle.append('k')
            if (grid[7][0] == 'r') castle.append('q')
        }
        if (castle.isEmpty()) castle.append('-')
        return "$sb $sideToMove $castle - 0 1"
    }
}
