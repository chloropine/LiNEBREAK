package cc.linebreak.feature.settings.onboarding

import androidx.compose.ui.graphics.toArgb
import java.util.concurrent.locks.LockSupport
import kotlin.math.max
import kotlin.math.min

/**
 * One frame of the field, ready to draw: the lit lattice, its needles as a mesh of coloured
 * vertices, and the few values the ground and mark shaders read, all from the same moment.
 */
internal class ResonanceFieldFrame {
    val cells = ResonanceFieldCells()

    /** The field's size in dp and its density (px per dp). */
    var width = 0f
    var height = 0f
    var density = 1f
    var dark = 1f
    var over = 0f
    var visible = 0f

    /** One vertex and colour array per [CHUNK] of needles, each drawn from offset 0. */
    var vertChunks: Array<FloatArray> = emptyArray()
        private set
    var colorChunks: Array<IntArray> = emptyArray()
        private set
    var needleCount = 0
        private set
    var hasContent = false

    val emberR: Float get() = mix(EMBER_LIGHT_R, EMBER_DARK_R, dark)
    val emberG: Float get() = mix(EMBER_LIGHT_G, EMBER_DARK_G, dark)
    val emberB: Float get() = mix(EMBER_LIGHT_B, EMBER_DARK_B, dark)
    val paperR: Float get() = mix(PAPER_LIGHT[0], PAPER_DARK[0], dark)
    val paperG: Float get() = mix(PAPER_LIGHT[1], PAPER_DARK[1], dark)
    val paperB: Float get() = mix(PAPER_LIGHT[2], PAPER_DARK[2], dark)
    val isGlowing: Boolean get() = dark > 0.01f

    /** Lights the lattice and lays out its needles. Safe on any one thread at a time. */
    fun build() {
        cells.compute(width, height)
        fillMesh()
        hasContent = true
    }

    /**
     * Each needle is a capsule's body as two rows of six vertices across it: the glow's edge, the
     * antialiased edge, and the solid core. Light themes leave the glow's quads out.
     */
    private fun fillMesh() {
        val count = cells.count
        needleCount = count
        if (vertChunks.size * CHUNK < count) {
            val capacity = max(count, cells.columns * cells.rows)
            val chunks = (capacity + CHUNK - 1) / CHUNK
            // The canvas reads as many colours as vertex floats.
            vertChunks = Array(chunks) { FloatArray(CHUNK * FLOATS_PER_NEEDLE) }
            colorChunks = Array(chunks) { IntArray(CHUNK * FLOATS_PER_NEEDLE) }
        }
        val k = density
        val emberR = emberR
        val emberG = emberG
        val emberB = emberB
        val inkR = mix(INK_LIGHT[0], INK_DARK[0], dark)
        val inkG = mix(INK_LIGHT[1], INK_DARK[1], dark)
        val inkB = mix(INK_LIGHT[2], INK_DARK[2], dark)
        val glowing = isGlowing
        val glowScale = 0.16f * dark
        val overAmount = over
        val hw = 0.5f / k
        val needles = cells.needles
        val vertChunks = vertChunks
        val colorChunks = colorChunks
        for (n in 0 until count) {
            val chunk = n / CHUNK
            val local = n - chunk * CHUNK
            val verts = vertChunks[chunk]
            val colors = colorChunks[chunk]
            val o = n * ResonanceFieldCells.STRIDE
            val cx = needles[o]
            val cy = needles[o + 1]
            val dx = needles[o + 2]
            val dy = needles[o + 3]
            val hl = needles[o + 4]
            val rad = needles[o + 5]
            val al = needles[o + 6]
            val e = needles[o + 7]
            val warm = needles[o + 8]

            var r = inkR + (emberR - inkR) * warm
            var g = inkG + (emberG - inkG) * warm
            var b = inkB + (emberB - inkB) * warm
            r += (1f - r) * overAmount
            g += (1f - g) * overAmount
            b += (1f - b) * overAmount
            val rgb = (channel(r) shl 16) or (channel(g) shl 8) or channel(b)

            val inner = max(rad - hw, 0f)
            val edge = rad + hw
            val outer = rad + GLOW_REACH
            val glow = al * e * glowScale
            val coreAlpha = ResonanceFieldCells.sat(min(1f, 2f * rad * k) * al + glow * FieldMath.expNeg(inner * inner / 1.5f))
            val edgeAlpha = if (glowing) ResonanceFieldCells.sat(glow * FieldMath.expNeg(edge * edge / 1.5f)) else 0f
            val coreColor = (channel(coreAlpha) shl 24) or rgb
            val edgeColor = (channel(edgeAlpha) shl 24) or rgb

            val length = hl + rad
            val nx = -dy
            val ny = dx
            var v = local * FLOATS_PER_NEEDLE
            var c = local * VERTS_PER_NEEDLE
            for (row in 0 until 2) {
                val along = if (row == 0) -length else length
                val px = cx + dx * along
                val py = cy + dy * along
                verts[v] = (px - nx * outer) * k
                verts[v + 1] = (py - ny * outer) * k
                verts[v + 2] = (px - nx * edge) * k
                verts[v + 3] = (py - ny * edge) * k
                verts[v + 4] = (px - nx * inner) * k
                verts[v + 5] = (py - ny * inner) * k
                verts[v + 6] = (px + nx * inner) * k
                verts[v + 7] = (py + ny * inner) * k
                verts[v + 8] = (px + nx * edge) * k
                verts[v + 9] = (py + ny * edge) * k
                verts[v + 10] = (px + nx * outer) * k
                verts[v + 11] = (py + ny * outer) * k
                colors[c] = rgb
                colors[c + 1] = edgeColor
                colors[c + 2] = coreColor
                colors[c + 3] = coreColor
                colors[c + 4] = edgeColor
                colors[c + 5] = rgb
                v += 12
                c += 6
            }
        }
    }

    companion object {
        const val VERTS_PER_NEEDLE = 12
        const val FLOATS_PER_NEEDLE = VERTS_PER_NEEDLE * 2
        /** Needles per draw: vertex indices are 16-bit. */
        const val CHUNK = 32767 / VERTS_PER_NEEDLE
        const val GLOW_INDEX_COUNT = 30
        const val PLAIN_INDEX_COUNT = 18
        private const val GLOW_REACH = 2.2f

        private const val EMBER_LIGHT_R = 0.72f
        private const val EMBER_LIGHT_G = 0.24f
        private const val EMBER_LIGHT_B = 0.14f
        private const val EMBER_DARK_R = 0.87f
        private const val EMBER_DARK_G = 0.35f
        private const val EMBER_DARK_B = 0.23f

        private val PAPER_LIGHT = rgb(ResonancePalette.make(dark = false).canvas.toArgb())
        private val PAPER_DARK = rgb(ResonancePalette.make(dark = true).canvas.toArgb())
        private val INK_LIGHT = rgb(ResonancePalette.make(dark = false).fg.toArgb())
        private val INK_DARK = rgb(ResonancePalette.make(dark = true).fg.toArgb())

        val GLOW_INDICES = needleIndices(0, 5)
        val PLAIN_INDICES = needleIndices(1, 4)

        private fun rgb(argb: Int) = floatArrayOf(
            ((argb shr 16) and 0xFF) / 255f,
            ((argb shr 8) and 0xFF) / 255f,
            (argb and 0xFF) / 255f,
        )

        /** Quads between columns [from] … [to] of each needle's two rows, for [CHUNK] needles. */
        private fun needleIndices(from: Int, to: Int): ShortArray {
            val quads = to - from
            val indices = ShortArray(CHUNK * quads * 6)
            var i = 0
            for (n in 0 until CHUNK) {
                val base = n * VERTS_PER_NEEDLE
                for (col in from until to) {
                    val a = (base + col).toShort()
                    val b = (base + col + 1).toShort()
                    val c = (base + 6 + col + 1).toShort()
                    val d = (base + 6 + col).toShort()
                    indices[i++] = a
                    indices[i++] = b
                    indices[i++] = c
                    indices[i++] = a
                    indices[i++] = c
                    indices[i++] = d
                }
            }
            return indices
        }

        private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t

        private fun channel(x: Float): Int = (ResonanceFieldCells.sat(x) * 255f + 0.5f).toInt()
    }
}

/**
 * Builds frames off the main thread, one at a time: [submit] hands it a frame, [take] returns it
 * once built. Parks while idle; allocates nothing per frame.
 */
internal class ResonanceFieldWorker : Thread("ResonanceField") {
    @Volatile private var job: ResonanceFieldFrame? = null
    @Volatile private var finished: ResonanceFieldFrame? = null
    @Volatile private var quit = false

    init {
        isDaemon = true
        priority = MAX_PRIORITY - 1
    }

    /** No frame is being built. */
    val isIdle: Boolean get() = job == null

    fun submit(frame: ResonanceFieldFrame) {
        finished = null
        job = frame
        LockSupport.unpark(this)
    }

    /** The frame built since the last call, or null. */
    fun take(): ResonanceFieldFrame? {
        if (job != null) return null
        val frame = finished
        finished = null
        return frame
    }

    fun shutdown() {
        quit = true
        LockSupport.unpark(this)
    }

    override fun run() {
        while (!quit) {
            val frame = job
            if (frame == null) {
                LockSupport.park(this)
                continue
            }
            frame.build()
            finished = frame
            job = null
        }
    }
}
