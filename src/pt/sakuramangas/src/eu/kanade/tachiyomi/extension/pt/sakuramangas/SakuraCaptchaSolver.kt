package eu.kanade.tachiyomi.extension.pt.sakuramangas

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

internal class RgbaImage(
    val width: Int,
    val height: Int,
    val argb: IntArray,
)

internal class CaptchaMatchResult(
    val perm: List<Int>,
    val score: Float,
    val minScore: Float,
    val margin: Float,
)

internal class CaptchaSolution(
    val match: CaptchaMatchResult,
    val links: List<List<List<Int>>>,
    val waitMs: Long,
)

internal fun decodeAndroidRgbaImage(bytes: ByteArray): RgbaImage? {
    val opts = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inScaled = false
        inPremultiplied = false
    }
    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
    return try {
        val pixels = IntArray(bmp.width * bmp.height)
        bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        RgbaImage(bmp.width, bmp.height, pixels)
    } finally {
        bmp.recycle()
    }
}

internal fun parseCaptchaTokenMinWait(token: String?): Long {
    if (token.isNullOrBlank()) return 0L
    val payloadPart = token.substringBefore('.', "")
    if (payloadPart.isEmpty()) return 0L
    return runCatching {
        val decoded = base64UrlDecode(payloadPart).decodeToString()
        val obj = decoded.parseAs<JsonObject>()
        obj["min"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
    }.getOrDefault(0L)
}

internal fun computeCaptchaMinWaitMs(payloadW: Int, token: String?): Long {
    val wClamped = (if (payloadW > 0) payloadW else 2000).coerceIn(600, 5000).toLong()
    val tokenMin = parseCaptchaTokenMinWait(token)
    return max(wClamped, tokenMin)
}

internal fun matchCaptchaIcons(
    bg: RgbaImage,
    sprite: RgbaImage,
    iconCount: Int,
    targets: List<List<Int>>,
): CaptchaMatchResult? {
    if (iconCount !in 3..6 || targets.size <= iconCount || targets.size > 8) return null
    val m = targets.size
    val tw = sprite.width / iconCount
    val th = sprite.height
    if (tw <= 0 || th <= 0 || bg.width < 44 || bg.height < 44) return null

    val bgGray = FloatArray(bg.width * bg.height) { idx ->
        val px = bg.argb[idx]
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF
        0.299f * r + 0.587f * g + 0.114f * b
    }

    val icons = Array(iconCount) { k ->
        val tile = FloatArray(th * tw)
        for (y in 0 until th) {
            val srcRow = y * sprite.width + k * tw
            val dstRow = y * tw
            for (x in 0 until tw) {
                val px = sprite.argb[srcRow + x]
                val a = ((px ushr 24) and 0xFF) / 255f
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                tile[dstRow + x] = a * lum
            }
        }
        tile
    }
    val flippedIcons = Array(iconCount) { k -> flipHorizontal(icons[k], tw, th) }

    // Stage 1: coarse search on 2x downscaled images (angles step 6 deg, full spatial coverage)
    val dw = bg.width / 2
    val dh = bg.height / 2
    val bgCoarse = downscale2x(bgGray, bg.width, bg.height)
    val dtw = tw / 2
    val dth = th / 2
    val coarseIcons = Array(iconCount) { k -> downscale2x(icons[k], tw, th) }
    val coarseFlipped = Array(iconCount) { k -> downscale2x(flippedIcons[k], tw, th) }

    val bestCoarse = Array(iconCount) {
        Array(m) {
            Array(2) { CoarseCandidate(-1, 0, 0, 0, -9f) }
        }
    }

    for (sizeIdx in COARSE_SIZES.indices) {
        val sz = COARSE_SIZES[sizeIdx]
        val patches = extractNormalizedPatches(bgCoarse, dw, dh, targets, sz, COARSE_OFFSETS, scaleDiv = 2.0)
        if (patches.isEmpty()) continue
        val grids = buildRotationGrids(dth, dtw, sz, COARSE_ANGLES)
        val templateBuf = FloatArray(sz * sz)

        for (k in 0 until iconCount) {
            for (flip in 0..1) {
                val src = if (flip == 0) coarseIcons[k] else coarseFlipped[k]
                for (grid in grids) {
                    sampleAndNormalize(src, dtw, grid, templateBuf)
                    for (patch in patches) {
                        val sc = dotProduct(templateBuf, patch.vec)
                        val cur = bestCoarse[k][patch.targetIdx][flip]
                        if (sc > cur.score) {
                            cur.sizeIdx = sizeIdx
                            cur.ang = grid.angle
                            cur.dxFull = patch.dx * 2
                            cur.dyFull = patch.dy * 2
                            cur.score = sc
                        }
                    }
                }
            }
        }
    }

    // Stage 2: full-resolution refinement around the best coarse candidate per (icon, target, flip)
    val fullPatchTables = Array(FULL_SIZES.size) { sizeIdx ->
        val sz = FULL_SIZES[sizeIdx]
        extractPatchTable(bgGray, bg.width, bg.height, targets, sz, FULL_OFFSETS)
    }
    val fullGridCache = Array(FULL_SIZES.size) { HashMap<Int, RotationGrid>() }
    val scoreMatrix = Array(iconCount) { FloatArray(m) { -9f } }

    for (k in 0 until iconCount) {
        for (j in 0 until m) {
            var bestScore = -9f
            for (flip in 0..1) {
                val cand = bestCoarse[k][j][flip]
                if (cand.sizeIdx < 0) continue
                val src = if (flip == 0) icons[k] else flippedIcons[k]
                val minSzIdx = max(0, cand.sizeIdx - 1)
                val maxSzIdx = min(FULL_SIZES.lastIndex, cand.sizeIdx + 1)

                for (sizeIdx in minSzIdx..maxSzIdx) {
                    val sz = FULL_SIZES[sizeIdx]
                    val patchMap = fullPatchTables[sizeIdx][j]
                    val templateBuf = FloatArray(sz * sz)
                    val gridMap = fullGridCache[sizeIdx]

                    for (dAng in FINE_ANGLE_DELTAS) {
                        val ang = cand.ang + dAng
                        if (ang < -45 || ang > 45) continue
                        val grid = gridMap.getOrPut(ang) { buildSingleGrid(th, tw, sz, ang) }
                        sampleAndNormalize(src, tw, grid, templateBuf)

                        for (dy in FINE_OFFSET_DELTAS) {
                            val oY = cand.dyFull + dy
                            if (oY < -4 || oY > 4) continue
                            for (dx in FINE_OFFSET_DELTAS) {
                                val oX = cand.dxFull + dx
                                if (oX < -4 || oX > 4) continue
                                val patchVec = patchMap[offsetKey(oX, oY)] ?: continue
                                val sc = dotProduct(templateBuf, patchVec)
                                if (sc > bestScore) {
                                    bestScore = sc
                                }
                            }
                        }
                    }
                }
            }
            scoreMatrix[k][j] = bestScore
        }
    }

    var best1Score = -1e9f
    var best2Score = -1e9f
    val best1Perm = IntArray(iconCount)
    val currentPerm = IntArray(iconCount)

    fun searchPerm(iconIdx: Int, usedMask: Int, accScore: Float) {
        if (iconIdx == iconCount) {
            if (accScore > best1Score) {
                best2Score = best1Score
                best1Score = accScore
                currentPerm.copyInto(best1Perm)
            } else if (accScore > best2Score) {
                best2Score = accScore
            }
            return
        }
        val row = scoreMatrix[iconIdx]
        for (slot in 0 until m) {
            val bit = 1 shl slot
            if ((usedMask and bit) != 0) continue
            currentPerm[iconIdx] = slot
            searchPerm(iconIdx + 1, usedMask or bit, accScore + row[slot])
        }
    }

    searchPerm(0, 0, 0f)
    if (best1Score < -1e8f) return null

    var minIconScore = Float.MAX_VALUE
    for (k in 0 until iconCount) {
        val sc = scoreMatrix[k][best1Perm[k]]
        if (sc < minIconScore) minIconScore = sc
    }

    return CaptchaMatchResult(
        perm = best1Perm.toList(),
        score = best1Score,
        minScore = minIconScore,
        margin = best1Score - best2Score,
    )
}

internal fun buildCaptchaLinks(
    homes: List<List<Int>>,
    targets: List<List<Int>>,
    perm: List<Int>,
    minWaitMs: Long,
    rng: Random = Random.Default,
): Pair<List<List<List<Int>>>, Long> {
    var tMono = rng.nextInt(1200, 4501)
    val links = ArrayList<List<List<Int>>>(perm.size)

    for (k in perm.indices) {
        val slot = perm[k]
        val hx = homes[k][0]
        val hy = homes[k][1]
        val tx = targets[slot][0]
        val ty = targets[slot][1]
        val ex = (tx + rng.nextDouble(-3.0, 3.0)).roundToInt()
        val ey = (ty + rng.nextDouble(-3.0, 3.0)).roundToInt()
        val nPts = rng.nextInt(15, 24)
        val dur = rng.nextInt(480, 951)
        val mx = (hx + ex) / 2.0 + rng.nextDouble(-22.0, 22.0)
        val my = (hy + ey) / 2.0 + rng.nextDouble(-18.0, 18.0)

        val pts = ArrayList<List<Int>>(nPts)
        pts.add(listOf(hx, hy, tMono))
        var tCur = tMono

        for (i in 1 until nPts) {
            val u = i / (nPts - 1).toDouble()
            val ue = if (u < 0.5) 2.0 * u * u else 1.0 - (-2.0 * u + 2.0).pow(2) / 2.0
            val oneMinus = 1.0 - ue
            var bx = oneMinus * oneMinus * hx + 2.0 * oneMinus * ue * mx + ue * ue * ex
            var by = oneMinus * oneMinus * hy + 2.0 * oneMinus * ue * my + ue * ue * ey
            if (i < nPts - 1) {
                bx += rng.nextDouble(-1.5, 1.5)
                by += rng.nextDouble(-1.5, 1.5)
            }
            val stepT = max(12, ((dur / (nPts - 1).toDouble()) * rng.nextDouble(0.65, 1.35)).roundToInt())
            tCur += stepT
            if (i == nPts - 1) {
                pts.add(listOf(ex, ey, tCur))
            } else {
                pts.add(listOf(bx.roundToInt(), by.roundToInt(), tCur))
            }
        }
        links.add(pts)
        tMono = tCur + rng.nextInt(320, 761)
    }

    val totalDragMs = (tMono - links[0][0][2]).toLong()
    val waitMs = max(
        minWaitMs + rng.nextLong(700L, 1601L),
        totalDragMs + rng.nextLong(500L, 1101L),
    )
    return links to waitMs
}

internal fun solveCaptchaChallenge(
    bg: RgbaImage,
    sprite: RgbaImage,
    payload: CaptchaChallengePayloadDto,
    rng: Random = Random.Default,
): CaptchaSolution? {
    if (payload.h.size != payload.l) return null
    val match = matchCaptchaIcons(bg, sprite, payload.l, payload.p) ?: return null
    val minWaitMs = computeCaptchaMinWaitMs(payload.w, payload.t)
    val (links, waitMs) = buildCaptchaLinks(payload.h, payload.p, match.perm, minWaitMs, rng)
    return CaptchaSolution(match = match, links = links, waitMs = waitMs)
}

internal fun decodeCaptchaKeyLatin1(keyB64: String?): String? {
    if (keyB64.isNullOrBlank()) return null
    val bytes = runCatching { Base64.getDecoder().decode(keyB64) }.getOrNull() ?: return null
    if (bytes.size != 32) return null
    return String(bytes, Charsets.ISO_8859_1)
}

private val COARSE_SIZES = intArrayOf(18, 19, 20, 22)
private val FULL_SIZES = intArrayOf(36, 38, 40, 44)
private val COARSE_ANGLES = IntArray(16) { -45 + it * 6 }
private val COARSE_OFFSETS = intArrayOf(-2, -1, 0, 1, 2)
private val FULL_OFFSETS = intArrayOf(-4, -2, 0, 2, 4)
private val FINE_ANGLE_DELTAS = intArrayOf(-3, 0, 3)
private val FINE_OFFSET_DELTAS = intArrayOf(-2, 0, 2)

private class CoarseCandidate(
    var sizeIdx: Int,
    var ang: Int,
    var dxFull: Int,
    var dyFull: Int,
    var score: Float,
)

private class PatchEntry(
    val targetIdx: Int,
    val dx: Int,
    val dy: Int,
    val vec: FloatArray,
)

private class RotationGrid(
    val angle: Int,
    val size: Int,
    val y0: IntArray,
    val x0: IntArray,
    val y1: IntArray,
    val x1: IntArray,
    val wy: FloatArray,
    val wx: FloatArray,
)

private fun offsetKey(dx: Int, dy: Int): Int = ((dx + 16) shl 8) or (dy + 16)

private fun flipHorizontal(src: FloatArray, w: Int, h: Int): FloatArray {
    val out = FloatArray(w * h)
    for (y in 0 until h) {
        val row = y * w
        for (x in 0 until w) {
            out[row + x] = src[row + (w - 1 - x)]
        }
    }
    return out
}

private fun downscale2x(src: FloatArray, w: Int, h: Int): FloatArray {
    val dw = w / 2
    val dh = h / 2
    val out = FloatArray(dw * dh)
    for (y in 0 until dh) {
        val r0 = (y * 2) * w
        val r1 = r0 + w
        val dstRow = y * dw
        for (x in 0 until dw) {
            val sx = x * 2
            out[dstRow + x] = 0.25f * (src[r0 + sx] + src[r0 + sx + 1] + src[r1 + sx] + src[r1 + sx + 1])
        }
    }
    return out
}

private fun buildRotationGrids(h: Int, w: Int, sz: Int, angles: IntArray): Array<RotationGrid> = Array(angles.size) { i ->
    buildSingleGrid(h, w, sz, angles[i])
}

private fun buildSingleGrid(h: Int, w: Int, sz: Int, angle: Int): RotationGrid {
    val n = sz * sz
    val y0Arr = IntArray(n) { -1 }
    val x0Arr = IntArray(n)
    val y1Arr = IntArray(n)
    val x1Arr = IntArray(n)
    val wyArr = FloatArray(n)
    val wxArr = FloatArray(n)

    val cy = (h - 1) / 2.0
    val cx = (w - 1) / 2.0
    val sy = h.toDouble() / sz
    val sx = w.toDouble() / sz
    val half = (sz - 1) / 2.0
    val rad = Math.toRadians(angle.toDouble())
    val c = cos(rad)
    val s = sin(rad)

    var idx = 0
    for (yi in 0 until sz) {
        val yy = (yi - half) * sy
        for (xi in 0 until sz) {
            val xx = (xi - half) * sx
            val ry = c * yy - s * xx + cy
            val rx = s * yy + c * xx + cx
            if (ry >= 0.0 && ry <= h - 1 && rx >= 0.0 && rx <= w - 1) {
                val y0 = kotlin.math.floor(ry).toInt().coerceIn(0, h - 1)
                val x0 = kotlin.math.floor(rx).toInt().coerceIn(0, w - 1)
                y0Arr[idx] = y0
                x0Arr[idx] = x0
                y1Arr[idx] = min(y0 + 1, h - 1)
                x1Arr[idx] = min(x0 + 1, w - 1)
                wyArr[idx] = (ry - y0).toFloat()
                wxArr[idx] = (rx - x0).toFloat()
            }
            idx++
        }
    }
    return RotationGrid(angle, sz, y0Arr, x0Arr, y1Arr, x1Arr, wyArr, wxArr)
}

private fun sampleAndNormalize(src: FloatArray, srcWidth: Int, grid: RotationGrid, out: FloatArray) {
    val n = out.size
    var sum = 0f
    for (i in 0 until n) {
        val y0 = grid.y0[i]
        if (y0 < 0) {
            out[i] = 0f
        } else {
            val x0 = grid.x0[i]
            val y1 = grid.y1[i]
            val x1 = grid.x1[i]
            val wy = grid.wy[i]
            val wx = grid.wx[i]
            val r0 = y0 * srcWidth
            val r1 = y1 * srcWidth
            val v = (1f - wy) * ((1f - wx) * src[r0 + x0] + wx * src[r0 + x1]) +
                wy * ((1f - wx) * src[r1 + x0] + wx * src[r1 + x1])
            out[i] = v
            sum += v
        }
    }
    normalizeInPlace(out, sum)
}

private fun extractNormalizedPatches(
    gray: FloatArray,
    w: Int,
    h: Int,
    targets: List<List<Int>>,
    sz: Int,
    offsets: IntArray,
    scaleDiv: Double,
): List<PatchEntry> {
    val list = ArrayList<PatchEntry>(targets.size * offsets.size * offsets.size)
    val half = sz / 2.0
    for (j in targets.indices) {
        val px = targets[j][0] / scaleDiv
        val py = targets[j][1] / scaleDiv
        for (dy in offsets) {
            val y0 = (py + dy - half).roundToInt()
            if (y0 < 0 || y0 + sz > h) continue
            for (dx in offsets) {
                val x0 = (px + dx - half).roundToInt()
                if (x0 < 0 || x0 + sz > w) continue
                list.add(PatchEntry(j, dx, dy, extractSinglePatch(gray, w, x0, y0, sz)))
            }
        }
    }
    return list
}

private fun extractPatchTable(
    gray: FloatArray,
    w: Int,
    h: Int,
    targets: List<List<Int>>,
    sz: Int,
    offsets: IntArray,
): Array<HashMap<Int, FloatArray>> {
    val half = sz / 2.0
    return Array(targets.size) { j ->
        val map = HashMap<Int, FloatArray>(offsets.size * offsets.size)
        val px = targets[j][0].toDouble()
        val py = targets[j][1].toDouble()
        for (dy in offsets) {
            val y0 = (py + dy - half).roundToInt()
            if (y0 < 0 || y0 + sz > h) continue
            for (dx in offsets) {
                val x0 = (px + dx - half).roundToInt()
                if (x0 < 0 || x0 + sz > w) continue
                map[offsetKey(dx, dy)] = extractSinglePatch(gray, w, x0, y0, sz)
            }
        }
        map
    }
}

private fun extractSinglePatch(gray: FloatArray, w: Int, x0: Int, y0: Int, sz: Int): FloatArray {
    val vec = FloatArray(sz * sz)
    var sum = 0f
    var idx = 0
    for (y in y0 until y0 + sz) {
        val row = y * w + x0
        for (x in 0 until sz) {
            val v = gray[row + x]
            vec[idx++] = v
            sum += v
        }
    }
    normalizeInPlace(vec, sum)
    return vec
}

private fun normalizeInPlace(vec: FloatArray, sum: Float) {
    val mean = sum / vec.size
    var normSq = 0f
    for (i in vec.indices) {
        val v = vec[i] - mean
        vec[i] = v
        normSq += v * v
    }
    val invNorm = 1f / (sqrt(normSq) + 1e-6f)
    for (i in vec.indices) {
        vec[i] *= invNorm
    }
}

private fun dotProduct(a: FloatArray, b: FloatArray): Float {
    var acc = 0f
    for (i in a.indices) {
        acc += a[i] * b[i]
    }
    return acc
}
