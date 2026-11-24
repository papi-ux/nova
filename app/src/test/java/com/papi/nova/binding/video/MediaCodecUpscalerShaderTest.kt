package com.papi.nova.binding.video

import java.io.File
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #352 as text and as arithmetic: the GLES shaders the MediaCodec upscaler compiles, held to their
 * sources, and their notices.
 *
 * There is no GPU in a JVM test, so this pins what the GPU will be given. SGSR 1's texel loads, read out
 * of the shader, are run through Nova's own CPU model of the PyroWave shader's gathers
 * ([PyroWaveSgsrReference]) and must give the same picture on noise, steps and lines; EASU's loads, read
 * out of the shader, must land on the texels AMD's layout names. Whether a device's GPU draws what the
 * shaders say is a separate, physical qualification.
 */
class MediaCodecUpscalerShaderTest {
    private val dir = "src/main/assets/upscaling"
    private fun text(path: String) = File(path).readText()
    private fun shader(name: String) = text("$dir/$name")

    /** The shader without comment lines. */
    private fun code(source: String) = source.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")

    private val all = listOf(
        MediaCodecGlesUpscaler.VERTEX_SHADER,
        MediaCodecGlesUpscaler.EASU_SHADER,
        MediaCodecGlesUpscaler.RCAS_SHADER,
        MediaCodecGlesUpscaler.SGSR_SHADER,
    )

    @Test fun everyShaderTheUpscalerLoadsIsGles30WithOneMainAndNoGather() {
        assertEquals("upscaling", MediaCodecGlesUpscaler.SHADER_DIRECTORY)
        for (name in all) {
            val source = shader(name)
            assertTrue(name, source.startsWith("#version 300 es\n"))
            val body = code(source)
            assertTrue(name, body.contains("precision highp float;"))
            assertFalse(name, body.contains("mediump") || body.contains("lowp"))
            assertEquals(name, 1, Regex("""void main\(\)""").findAll(body).count())
            assertFalse(name, body.contains("textureGather"))
            assertFalse(name, body.contains("gl_FragColor") || body.contains("#include"))
            for ((open, close) in listOf('{' to '}', '(' to ')', '[' to ']')) {
                var depth = 0
                for (c in body) {
                    if (c == open) depth++
                    if (c == close) depth--
                    assertTrue(name, depth >= 0)
                }
                assertEquals(name, 0, depth)
            }
            if (name.endsWith(".frag")) assertTrue(name, body.contains("out vec4 colour;"))
        }
        for (name in listOf(MediaCodecGlesUpscaler.EASU_SHADER, MediaCodecGlesUpscaler.SGSR_SHADER)) {
            val source = shader(name)
            assertEquals(name, "#extension GL_OES_EGL_image_external_essl3 : require", source.lines()[1])
            assertTrue(name, source.contains("uniform highp samplerExternalOES source;"))
            assertTrue(name, source.contains("uniform mat4 textureTransform;"))
        }
        // The uniforms the Kotlin side sets are the ones the shaders declare.
        val kotlin = text("src/main/java/com/papi/nova/binding/video/MediaCodecGlesUpscaler.kt")
        for (uniform in listOf("con\$i", "sharpness", "viewportInfo", "edgeSharpness", "lumaWeights", "textureTransform", "source")) {
            assertTrue(uniform, kotlin.contains("\"$uniform\""))
        }
        for (i in 0 until 4) assertTrue(shader(MediaCodecGlesUpscaler.EASU_SHADER).contains("uniform vec4 con$i;"))
        assertTrue(shader(MediaCodecGlesUpscaler.RCAS_SHADER).contains("uniform float sharpness;"))
        val sgsr = shader(MediaCodecGlesUpscaler.SGSR_SHADER)
        for (line in listOf("uniform vec4 viewportInfo;", "uniform float edgeSharpness;", "uniform vec3 lumaWeights;")) {
            assertTrue(line, sgsr.contains(line))
        }
    }

    // SGSR 1.

    private val pyrowaveShader = "src/main/jni/pyrowave-core/shaders/sgsr1.frag"

    /** From `float mean` to the store, one trimmed statement a line. */
    private fun filterBlock(source: String) = code(source)
        .substringAfter("float mean =").substringBefore("colour = vec4(rgb, 1.0);")
        .lines().map { it.trim() }.filter { it.isNotEmpty() }

    @Test fun theGlesFilterIsNovasPyroWaveFilterStatementForStatement() {
        val ours = shader(MediaCodecGlesUpscaler.SGSR_SHADER)
        val pyrowave = text(pyrowaveShader)
        val theirs = filterBlock(pyrowave).map { it.replace("sgsr.edge_sharpness", "edgeSharpness") }
        assertTrue(theirs.size > 30)
        assertEquals(theirs, filterBlock(ours))
        for (shared in listOf(
            "float wA = x - 4.0;",
            "float wB = x * wA - wA;",
            "float x = ((dx * dx) + (dy * dy)) * 0.55 + clamp(abs(c) * std_inv, 0.0, 1.0);",
            "vec2 img_coord = uv * ",
            "vec2 img_coord_pixel = floor(img_coord);",
            "vec2 pl = img_coord - img_coord_pixel;",
            "float edge_vote = abs(left.z - left.y) + abs(y - left.y) + abs(y - left.z);",
            "if (edge_vote > 8.0 / 255.0) {",
        )) {
            assertTrue(shared, pyrowave.contains(shared))
            assertTrue(shared, ours.contains(shared))
        }
        assertTrue(ours.contains("vec2 img_coord = uv * viewportInfo.zw + vec2(-0.5, 0.5);"))
        assertTrue(ours.contains("float y = dot(rgb, lumaWeights);"))
        // The PyroWave shader stays as #304 left it: this change only reads it.
        assertTrue(pyrowave.contains("layout(push_constant) uniform Sgsr {"))
    }

    /** The texels each of left, right and up_down loads, in component order, relative to img_coord_pixel. */
    private fun parsedTaps(): Map<String, List<Pair<Int, Int>>> {
        val body = code(shader(MediaCodecGlesUpscaler.SGSR_SHADER))
        return listOf("left", "right", "up_down").associateWith { name ->
            val declaration = body.substringAfter("vec4 $name = vec4(").substringBefore(");\n")
            Regex("""load_luma\(img_coord_pixel(?: \+ vec2\((-?\d)\.0, (-?\d)\.0\))?\)""").findAll(declaration).map {
                (it.groupValues[1].ifEmpty { "0" }.toInt()) to (it.groupValues[2].ifEmpty { "0" }.toInt())
            }.toList()
        }
    }

    @Test fun eachLoadIsTheTexelAVulkanGatherReturnsInItsComponentOrder() {
        // textureGather at the texel corner c: (c.x - 1, c.y), c, (c.x, c.y - 1), (c.x - 1, c.y - 1).
        fun gather(cx: Int, cy: Int) = listOf(cx - 1 to cy, cx to cy, cx to cy - 1, cx - 1 to cy - 1)
        val taps = parsedTaps()
        assertEquals(gather(0, 0), taps["left"])
        assertEquals(gather(2, 0), taps["right"])
        val up = gather(1, -1)
        val down = gather(1, 1)
        assertEquals(listOf(up[3], up[2], down[1], down[0]), taps["up_down"])
    }

    /** sgsr1.frag's luma delta, computed from the loads the shader text makes, on a luma field. */
    private fun glesLumaDelta(
        luma: (Int, Int) -> Double,
        bilinearLuma: (Double, Double) -> Double,
        w: Int,
        h: Int,
        u: Double,
        v: Double,
        taps: Map<String, List<Pair<Int, Int>>>,
    ): Double? {
        val y = bilinearLuma(u, v)
        val imgX = u * w - 0.5
        val imgY = v * h + 0.5
        val px = floor(imgX)
        val py = floor(imgY)
        val plX = imgX - px
        val plY = imgY - py
        val load = { name: String ->
            taps.getValue(name).map { (dx, dy) -> luma(px.toInt() + dx, py.toInt() + dy) }.toDoubleArray()
        }
        val left = load("left")
        if (abs(left[2] - left[1]) + abs(y - left[1]) + abs(y - left[2]) <= 8.0 / 255.0) return null
        val right = load("right")
        val upDown = load("up_down")
        val mean = (left[1] + left[2] + right[0] + right[3]) * 0.25
        for (k in 0 until 4) {
            left[k] -= mean
            right[k] -= mean
            upDown[k] -= mean
        }
        val centre = y - mean
        val sum = (((((abs(left[0]) + abs(left[1])) + abs(left[2])) + abs(left[3])) +
            (((abs(right[0]) + abs(right[1])) + abs(right[2])) + abs(right[3]))) +
            (((abs(upDown[0]) + abs(upDown[1])) + abs(upDown[2])) + abs(upDown[3])))
        val stdInv = 2.181818 / sum
        val values = mapOf(
            "up_down.x" to upDown[0], "up_down.y" to upDown[1], "up_down.z" to upDown[2], "up_down.w" to upDown[3],
            "left.x" to left[0], "left.y" to left[1], "left.z" to left[2], "left.w" to left[3],
            "right.x" to right[0], "right.y" to right[1], "right.z" to right[2], "right.w" to right[3],
        )
        var weight = 0.0
        var weighted = 0.0
        for (tap in PyroWaveSgsrReference.TAPS) {
            val dx = plX + tap.dx
            val dy = plY + tap.dy
            val c = values.getValue(tap.source)
            val x = ((dx * dx) + (dy * dy)) * 0.55 + (abs(c) * stdInv).coerceIn(0.0, 1.0)
            var wA = x - 4.0
            val wB = x * wA - wA
            wA *= wA
            weight += wB * wA
            weighted += wB * wA * c
        }
        if (weight <= 0.0) return null
        val maxY = max(max(left[1], left[2]), max(right[0], right[3]))
        val minY = min(min(left[1], left[2]), min(right[0], right[3]))
        val finalY = min(max(2.0 * (weighted / weight), minY), maxY)
        return (finalY - centre).coerceIn(-23.0 / 255.0, 23.0 / 255.0)
    }

    private fun gles(planes: PyroWaveSgsrReference.Planes, u: Double, v: Double, taps: Map<String, List<Pair<Int, Int>>>) =
        glesLumaDelta(
            { i, j -> PyroWaveSgsrReference.texel(planes.luma, planes.width, planes.height, i, j) },
            { uu, vv -> PyroWaveSgsrReference.bilinear(planes.luma, planes.width, planes.height, uu, vv) },
            planes.width, planes.height, u, v, taps,
        )

    private val patterns = listOf(
        PyroWaveSgsrReference.Patterns.noise(24, 16, true, 352),
        PyroWaveSgsrReference.Patterns.noise(24, 16, true, 1352),
        PyroWaveSgsrReference.Patterns.step(24, 16, true, 11, 0.1, 0.9),
        PyroWaveSgsrReference.Patterns.lines(24, 16, true, 4),
        PyroWaveSgsrReference.Patterns.ramp(24, 16, true, 0.05, 0.95, 1, 1),
    )

    /** 2x and 1.5x: neither puts a sample exactly on a texel boundary, where either quad is right. */
    private val outputs = listOf(48 to 32, 36 to 24)

    /** Every output pixel of every pattern; the count of pixels where an edge was filtered. */
    private fun compare(taps: Map<String, List<Pair<Int, Int>>>, onMismatch: (String) -> Unit): Int {
        var edges = 0
        for (planes in patterns) for ((ow, oh) in outputs) for (oy in 0 until oh) for (ox in 0 until ow) {
            val u = (ox + 0.5) / ow
            val v = (oy + 0.5) / oh
            val reference = PyroWaveSgsrReference.lumaDelta(planes, u, v)
            val ours = gles(planes, u, v, taps)
            if (reference != null) edges++
            val same = if (reference == null || ours == null) reference == ours else abs(reference - ours) < 1e-12
            if (!same) onMismatch("$ow x $oh at $ox,$oy: reference $reference, gles $ours")
        }
        return edges
    }

    @Test fun theShadersLoadsGiveThePyroWaveModelsPictureOnNoiseStepsAndLines() {
        val edges = compare(parsedTaps()) { throw AssertionError(it) }
        assertTrue("the patterns must exercise the filter, not only flat areas: $edges", edges > 500)
    }

    @Test fun theComparisonCatchesASingleMisplacedTap() {
        val taps = parsedTaps().toMutableMap()
        val right = taps.getValue("right").toMutableList()
        right[0] = right[0].first to right[0].second - 1
        taps["right"] = right
        var mismatches = 0
        compare(taps) { mismatches++ }
        assertTrue("a wrong tap must show: $mismatches", mismatches > 50)
    }

    @Test fun edgesFoundOnLumaFromRgbAreEdgesFoundOnTheLumaPlane() {
        // An RGB frame whose Rec. 709 luma is the plane exactly, with colour that moves no luma.
        val weights = MediaCodecUpscalerConstants.lumaWeights(com.papi.nova.nvstream.jni.MoonBridge.COLORSPACE_REC_709)
        val planes = PyroWaveSgsrReference.Patterns.noise(24, 16, true, 7)
        val random = java.util.Random(11)
        val rgb = Array(planes.width * planes.height) {
            val l = (planes.luma[it].toInt() and 0xff) / 255.0
            val a = (random.nextDouble() - 0.5) * 0.2
            val b = (random.nextDouble() - 0.5) * 0.2
            val c = -(weights[0] * a + weights[1] * b) / weights[2]
            doubleArrayOf(l + a, l + b, l + c)
        }
        val lumaOf = { i: Int, j: Int ->
            val p = rgb[j.coerceIn(0, planes.height - 1) * planes.width + i.coerceIn(0, planes.width - 1)]
            weights[0] * p[0] + weights[1] * p[1] + weights[2] * p[2]
        }
        val bilinearLuma = { u: Double, v: Double ->
            val x = u * planes.width - 0.5
            val y = v * planes.height - 0.5
            val i = floor(x).toInt()
            val j = floor(y).toInt()
            val fx = x - i
            val fy = y - j
            (lumaOf(i, j) * (1 - fx) + lumaOf(i + 1, j) * fx) * (1 - fy) + (lumaOf(i, j + 1) * (1 - fx) + lumaOf(i + 1, j + 1) * fx) * fy
        }
        val taps = parsedTaps()
        var edges = 0
        for (oy in 0 until 32) for (ox in 0 until 48) {
            val u = (ox + 0.5) / 48
            val v = (oy + 0.5) / 32
            val reference = PyroWaveSgsrReference.lumaDelta(planes, u, v)
            val ours = glesLumaDelta(lumaOf, bilinearLuma, planes.width, planes.height, u, v, taps)
            if (reference == null) {
                assertEquals("$ox,$oy", null, ours)
            } else {
                edges++
                assertNotNull("$ox,$oy", ours)
                assertEquals("$ox,$oy", reference, ours!!, 1e-6)
            }
        }
        assertTrue(edges > 100)
    }

    @Test fun theFilterIsTheSameEitherWayUpSoGlRowOrderIsSafe() {
        for (source in patterns) {
            val w = source.width
            val h = source.height
            val flipped = PyroWaveSgsrReference.Planes(
                w, h, true,
                ByteArray(w * h) { source.luma[(h - 1 - it / w) * w + it % w] },
                source.cb, source.cr,
            )
            for ((ow, oh) in outputs) for (oy in 0 until oh) for (ox in 0 until ow) {
                val u = (ox + 0.5) / ow
                val v = (oy + 0.5) / oh
                val upright = PyroWaveSgsrReference.lumaDelta(source, u, v)
                val mirrored = PyroWaveSgsrReference.lumaDelta(flipped, u, 1.0 - v)
                if (upright == null || mirrored == null) {
                    assertEquals("$ox,$oy", upright, mirrored)
                } else {
                    assertEquals("$ox,$oy", upright, mirrored, 1e-12)
                }
            }
        }
    }

    @Test fun theSgsrConstantsAreThePyroWaveRenderersOnes() {
        val header = text("src/main/jni/pyrowave-core/pyrowave_renderer.h")
        assertTrue(header.contains("static constexpr float k_sgsr_edge_sharpness = 2.0f;"))
        assertEquals(2.0f, MediaCodecUpscalerConstants.SGSR_EDGE_SHARPNESS, 0f)
        val viewport = MediaCodecUpscalerConstants.sgsrViewport(1280, 720)
        assertEquals(1f / 1280, viewport[0], 0f)
        assertEquals(1f / 720, viewport[1], 0f)
        assertEquals(1280f, viewport[2], 0f)
        assertEquals(720f, viewport[3], 0f)
        val bt709 = MediaCodecUpscalerConstants.lumaWeights(com.papi.nova.nvstream.jni.MoonBridge.COLORSPACE_REC_709)
        val bt601 = MediaCodecUpscalerConstants.lumaWeights(com.papi.nova.nvstream.jni.MoonBridge.COLORSPACE_REC_601)
        assertEquals(1.0, bt709.sum().toDouble(), 1e-6)
        assertEquals(1.0, bt601.sum().toDouble(), 1e-6)
        // The coefficients PyroWave's own matrix inverts (Kr = 1 - 1.5748 / 2 ... in REC709's terms).
        assertEquals(0.2126, bt709[0].toDouble(), 1e-6)
        assertEquals(0.0722, bt709[2].toDouble(), 1e-6)
        assertEquals(1.8556, 2.0 * (1.0 - bt709[2]), 1e-4)
        assertEquals(1.5748, 2.0 * (1.0 - bt709[0]), 1e-4)
    }

    // FSR 1.

    /** AMD's EASU layout: each named texel's offset from the quad's top left, F. */
    private val amdLayout = mapOf(
        "b" to (0 to -1), "c" to (1 to -1),
        "e" to (-1 to 0), "f" to (0 to 0), "g" to (1 to 0), "h" to (2 to 0),
        "i" to (-1 to 1), "j" to (0 to 1), "k" to (1 to 1), "l" to (2 to 1),
        "n" to (0 to 2), "o" to (1 to 2),
    )

    @Test fun eachEasuLoadLandsOnTheTexelAmdNamesIt() {
        val body = code(shader(MediaCodecGlesUpscaler.EASU_SHADER))
        for (line in listOf(
            "vec2 p0 = fp * con1.xy + con1.zw;",
            "vec2 p1 = p0 + con2.xy;",
            "vec2 p2 = p0 + con2.zw;",
            "vec2 p3 = p0 + con3.xy;",
            "vec2 halfTexel = 0.5 * con1.xy;",
        )) assertTrue(line, body.contains(line))
        val loads = Regex("""vec3 ([a-z]) = loadColor\((p\d) (?:([+-]) halfTexel(?: \* vec2\((-?1)\.0, (-?1)\.0\))?)\);""")
            .findAll(body).toList()
        assertEquals(12, loads.size)

        val (w, h) = 1280 to 720
        val con = MediaCodecUpscalerConstants.easu(w, h, 1920, 1080).map { it.toDouble() }
        for ((fx, fy) in listOf(0 to 0, 5 to 9, 640 to 360, 1270 to 712)) {
            val p0 = (fx * con[4] + con[6]) to (fy * con[5] + con[7])
            val p = mapOf(
                "p0" to p0,
                "p1" to ((p0.first + con[8]) to (p0.second + con[9])),
                "p2" to ((p0.first + con[10]) to (p0.second + con[11])),
                "p3" to ((p0.first + con[12]) to (p0.second + con[13])),
            )
            for (match in loads) {
                val name = match.groupValues[1]
                val base = p.getValue(match.groupValues[2])
                val sign = if (match.groupValues[3] == "-") -1 else 1
                val sx = sign * (match.groupValues[4].ifEmpty { "1" }.toInt())
                val sy = sign * (match.groupValues[5].ifEmpty { "1" }.toInt())
                val x = base.first + sx * 0.5 * con[4]
                val y = base.second + sy * 0.5 * con[5]
                // A load at a texel centre: half a texel from either edge.
                val tx = x * w
                val ty = y * h
                assertEquals("$name centre x", 0.5, tx - floor(tx), 1e-3)
                assertEquals("$name centre y", 0.5, ty - floor(ty), 1e-3)
                assertEquals("$name at $fx,$fy", amdLayout.getValue(name), (floor(tx).toInt() - fx) to (floor(ty).toInt() - fy))
            }
        }
    }

    @Test fun eachEasuTapAndDirectionSetUsesTheGeometryOfItsTexels() {
        val body = code(shader(MediaCodecGlesUpscaler.EASU_SHADER))
        val taps = Regex("""FsrEasuTapF\(aC, aW, vec2\(\s*(-?\d)\.0,\s*(-?\d)\.0\) - pp, dir, len2, lob, clp, ([a-z])\);""")
            .findAll(body).map { it.groupValues[3] to (it.groupValues[1].toInt() to it.groupValues[2].toInt()) }.toList()
        assertEquals(12, taps.size)
        assertEquals(amdLayout.keys, taps.map { it.first }.toSet())
        for ((name, offset) in taps) assertEquals(name, amdLayout.getValue(name), offset)

        // Each of the quad's four texels votes with the texels above, left, itself, right and below.
        val sets = Regex("""FsrEasuSetF\(dir, len, [^,]+, luma\(([a-z])\), luma\(([a-z])\), luma\(([a-z])\), luma\(([a-z])\), luma\(([a-z])\)\);""")
            .findAll(body).map { it.groupValues.drop(1) }.toList()
        assertEquals(4, sets.size)
        for (set in sets) {
            val (cx, cy) = amdLayout.getValue(set[2])
            assertEquals(set.toString(), listOf(cx to cy - 1, cx - 1 to cy, cx to cy, cx + 1 to cy, cx to cy + 1), set.map { amdLayout.getValue(it) })
        }
        assertEquals(listOf("f", "g", "j", "k"), sets.map { it[2] })
        assertTrue(body.contains("return clamp(aC / aW, min4, max4);"))
        assertTrue(body.contains("colour = vec4(FsrEasuF(gl_FragCoord.xy - vec2(0.5)), 1.0);"))
    }

    @Test fun theEasuConstantsAreAmdsFsrEasuConForTheWholeFrame() {
        for ((input, output) in listOf((1280 to 720) to (1920 to 1080), (960 to 540) to (2400 to 1080), (1 to 1) to (3 to 2))) {
            val (iw, ih) = input
            val (ow, oh) = output
            val con = MediaCodecUpscalerConstants.easu(iw, ih, ow, oh)
            // ffx_fsr1.h FsrEasuCon with inputViewport = inputSize = the frame, outputSize = the buffer.
            val amd = floatArrayOf(
                iw * (1f / ow), ih * (1f / oh), 0.5f * iw * (1f / ow) - 0.5f, 0.5f * ih * (1f / oh) - 0.5f,
                1f / iw, 1f / ih, 1f * (1f / iw), -1f * (1f / ih),
                -1f * (1f / iw), 2f * (1f / ih), 1f * (1f / iw), 2f * (1f / ih),
                0f * (1f / iw), 4f * (1f / ih), 0f, 0f,
            )
            assertEquals(16, con.size)
            for (k in 0 until 16) assertEquals("con${k / 4}[${k % 4}]", amd[k], con[k], 1e-7f)
        }
    }

    @Test fun rcasIsAmdsArithmeticWithOneStopOfSharpness() {
        assertEquals(1f, MediaCodecUpscalerConstants.rcas(0f), 0f)
        assertEquals(0.5f, MediaCodecUpscalerConstants.rcas(), 1e-7f)
        assertEquals(0.25f, MediaCodecUpscalerConstants.rcas(2f), 1e-7f)
        val body = code(shader(MediaCodecGlesUpscaler.RCAS_SHADER))
        assertTrue(body.contains("float lobe = max(-(0.25 - 1.0 / 16.0), min(max(max(lobes.r, lobes.g), lobes.b), 0.0)) * sharpness;"))
        assertTrue(body.contains("return (lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0);"))
        assertTrue(body.contains("vec3 hitMax = (1.0 - max(mx4, e)) / min(4.0 * mn4 - 4.0, vec3(-1.0e-8));"))
        assertEquals(6, Regex("""FsrRcasLoadF\(""").findAll(body).count()) // the definition and five taps
        assertTrue(body.contains("colour = vec4(FsrRcasF(ivec2(gl_FragCoord.xy)), 1.0);"))
    }

    // Provenance.

    private val licences = "src/main/assets/licenses"

    @Test fun attributionTravelsWithEachShaderAndTheApk() {
        val fsr = text("$licences/NOTICE-FSR1.txt")
        for (line in listOf(
            "GPUOpen-Effects/FidelityFX-FSR/blob/a21ffb8f6c13233ba336352bdff293894c706575/ffx-fsr/ffx_fsr1.h",
            "Header sha256: 93c3922362ea7fc99cbcc698ca30c98de4f8c246d1fbb0b09e015ddef38ce3a5",
            "sha256 db089274ce766da70f5b7d791029c3486f9f9e27c8c79c652689603d3192e802",
            "Copyright (c) 2021 Advanced Micro Devices, Inc. All rights reserved.",
            "The above copyright notice and this permission notice shall be included in",
            "THE SOFTWARE IS PROVIDED \"AS IS\", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR",
            "Nightjar revision: 0659cd2e627e44c5861f287831456cf3ce2d71b9",
            "easu.frag sha256: 210ac1c781758ca113dcf355ab7dac58acae8fba9040986f92a3e5d5600fee64",
            "rcas.frag sha256: be1ead8bbcbcc9be9e884855aadb36a65200c79502d0f4d6cf63781bdb61990e",
        )) assertTrue(line, fsr.contains(line))
        for (name in listOf(MediaCodecGlesUpscaler.EASU_SHADER, MediaCodecGlesUpscaler.RCAS_SHADER)) {
            val source = shader(name)
            assertTrue(name, source.contains("Copyright (c) 2021 Advanced Micro Devices, Inc."))
            assertTrue(name, source.contains("licenses/NOTICE-FSR1.txt"))
            assertTrue(name, source.contains("RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9"))
        }

        val sgsr = text("$licences/NOTICE-SGSR1-GLES.txt")
        val pyrowaveNotice = text("$licences/NOTICE-SGSR1.txt")
        val licenceBlock = { notice: String -> notice.substring(notice.indexOf("Upstream LICENSE (BSD-3-Clause)")) }
        assertEquals("the same BSD-3-Clause text as #304's notice", licenceBlock(pyrowaveNotice), licenceBlock(sgsr))
        for (line in listOf(
            "SnapdragonGameStudios/snapdragon-gsr/blob/d926f074bcb9d714e179f1ce0fcb9ee2eeb5074e/sgsr/v1/include/glsl/sgsr1_shader_mobile.frag",
            "Shader sha256: 93e8db987dc79f62e68805f968d63989e5d50daebe4d040e4c7104047ad49139",
            "Copyright (c) 2025, Qualcomm Innovation Center, Inc. All rights reserved.",
            "Copyright (c) 2023, Qualcomm Innovation Center, Inc. All rights reserved.",
            "Port sha256: 650baa69fe8ccc42a439c7873efc96e758fe59a10e3adf519c8e843f062e7890",
            "Redistributions in binary form must reproduce the above copyright notice,",
            "SPDX-License-Identifier: BSD-3-Clause",
        )) assertTrue(line, sgsr.contains(line))
        val source = shader(MediaCodecGlesUpscaler.SGSR_SHADER)
        assertTrue(source.contains("// Copyright (c) 2025, Qualcomm Innovation Center, Inc. All rights reserved."))
        assertTrue(source.contains("// SPDX-License-Identifier: BSD-3-Clause"))
        assertTrue(source.contains("licenses/NOTICE-SGSR1-GLES.txt"))
        assertTrue(source.contains("RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9"))
        // Each shader carries its own upscaler's name and never the other's.
        assertFalse(Regex("\\bFSR\\b|EASU|RCAS").containsMatchIn(code(source)))
        assertFalse(code(shader(MediaCodecGlesUpscaler.EASU_SHADER)).contains("SGSR"))

        // The Kotlin adapted from Nightjar names the file and revision it came from.
        for ((file, hash) in mapOf(
            "MediaCodecGlesUpscaler.kt" to "b3a30d7322aecffb03f06038ee0cef4826c95fda1c5d64f4d4892c3ac55fbbd2",
            "MediaCodecUpscalerFrames.kt" to "22b0e5022ed677416f1a9bb5cb3e47c8879efa591a31dd14afcdadd1bd308f1e",
            "MediaCodecUpscalerHealth.kt" to "b57d15bdd5f99a09864838207075ca923a5dbf4b38897c61bfda349ff9aeea01",
            "MediaCodecUpscalerConstants.kt" to "ed6f72e4c926517ede71fa62c442b08a547dec63761547e96d8de0602f27b8b8",
        )) {
            val kotlin = text("src/main/java/com/papi/nova/binding/video/$file")
            assertTrue(file, kotlin.contains("RamazanKara/nightjar@0659cd2e627e44c5861f287831456cf3ce2d71b9"))
            assertTrue(file, kotlin.contains(hash))
            assertTrue(file, kotlin.contains("GPL-3.0"))
        }
    }
}
