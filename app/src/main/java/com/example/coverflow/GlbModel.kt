package com.example.coverflow

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Loads a binary glTF (.glb) and draws it with a small software rasteriser (no extra libraries).
// Supports meshes, node transforms, base colour and base colour textures. No animations or Draco.
class GlbModel private constructor(private val prims: List<Prim>, val guessOrient: Int) {

    private class Prim(
        val pos: FloatArray, val nrm: FloatArray, val uv: FloatArray?, val idx: IntArray,
        val r: Float, val g: Float, val b: Float, val tex: IntArray?, val tw: Int, val th: Int
    )

    val triangles: Int = prims.sumOf { it.idx.size / 3 }

    companion object {
        const val SIZE = 400
        private const val BUFFERS = 3

        fun parse(data: ByteArray): GlbModel {
            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            if (data.size < 20 || bb.getInt(0) != 0x46546C67) throw Exception("Not a .glb file")
            var off = 12
            var json: JSONObject? = null
            var bin: ByteArray? = null
            while (off + 8 <= data.size) {
                val len = bb.getInt(off); val type = bb.getInt(off + 4)
                val start = off + 8
                if (len < 0 || start + len > data.size) break
                if (type == 0x4E4F534A && json == null) json = JSONObject(String(data, start, len, Charsets.UTF_8))
                else if (type == 0x004E4942 && bin == null) bin = data.copyOfRange(start, start + len)
                off = start + ((len + 3) and 3.inv())
            }
            if (json == null || bin == null) throw Exception("Model has no data")
            return Reader(json, bin).build()
        }
    }

    private class Reader(val j: JSONObject, val bin: ByteArray) {
        val buf: ByteBuffer = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN)
        val list = ArrayList<Prim>()
        val images = HashMap<Int, Triple<IntArray, Int, Int>?>()

        fun build(): GlbModel {
            val req = j.optJSONArray("extensionsRequired")
            if (req != null) for (i in 0 until req.length()) {
                val e = req.getString(i)
                if (e == "KHR_draco_mesh_compression" || e == "EXT_meshopt_compression")
                    throw Exception("Compressed models aren't supported")
            }
            val nodes = j.optJSONArray("nodes")
            val meshes = j.optJSONArray("meshes") ?: throw Exception("Model has no meshes")
            val ident = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
            val scenes = j.optJSONArray("scenes")
            val roots = ArrayList<Int>()
            if (nodes != null && scenes != null && scenes.length() > 0) {
                val sc = scenes.getJSONObject(j.optInt("scene", 0).coerceIn(0, scenes.length() - 1))
                val ns = sc.optJSONArray("nodes")
                if (ns != null) for (i in 0 until ns.length()) roots.add(ns.getInt(i))
            }
            if (roots.isEmpty()) {
                if (nodes != null) {
                    for (i in 0 until nodes.length()) roots.add(i)
                } else {
                    for (i in 0 until meshes.length()) addMesh(i, ident)
                }
            }
            for (r in roots) visit(r, ident, 0)
            if (list.isEmpty()) throw Exception("Model has no triangles")
            return finish()
        }

        fun visit(i: Int, parent: FloatArray, depth: Int) {
            if (depth > 64) return
            val node = j.getJSONArray("nodes").getJSONObject(i)
            val m = mul(parent, local(node))
            if (node.has("mesh")) addMesh(node.getInt("mesh"), m)
            val ch = node.optJSONArray("children")
            if (ch != null) for (k in 0 until ch.length()) visit(ch.getInt(k), m, depth + 1)
        }

        fun local(n: JSONObject): FloatArray {
            val a = n.optJSONArray("matrix")
            if (a != null && a.length() == 16) return FloatArray(16) { a.getDouble(it).toFloat() }
            val t = n.optJSONArray("translation"); val r = n.optJSONArray("rotation"); val s = n.optJSONArray("scale")
            val tx = t?.getDouble(0)?.toFloat() ?: 0f; val ty = t?.getDouble(1)?.toFloat() ?: 0f; val tz = t?.getDouble(2)?.toFloat() ?: 0f
            val qx = r?.getDouble(0)?.toFloat() ?: 0f; val qy = r?.getDouble(1)?.toFloat() ?: 0f
            val qz = r?.getDouble(2)?.toFloat() ?: 0f; val qw = r?.getDouble(3)?.toFloat() ?: 1f
            val sx = s?.getDouble(0)?.toFloat() ?: 1f; val sy = s?.getDouble(1)?.toFloat() ?: 1f; val sz = s?.getDouble(2)?.toFloat() ?: 1f
            val m = FloatArray(16)
            m[0] = (1 - 2 * (qy * qy + qz * qz)) * sx; m[1] = (2 * (qx * qy + qz * qw)) * sx; m[2] = (2 * (qx * qz - qy * qw)) * sx
            m[4] = (2 * (qx * qy - qz * qw)) * sy; m[5] = (1 - 2 * (qx * qx + qz * qz)) * sy; m[6] = (2 * (qy * qz + qx * qw)) * sy
            m[8] = (2 * (qx * qz + qy * qw)) * sz; m[9] = (2 * (qy * qz - qx * qw)) * sz; m[10] = (1 - 2 * (qx * qx + qy * qy)) * sz
            m[12] = tx; m[13] = ty; m[14] = tz; m[15] = 1f
            return m
        }

        fun mul(a: FloatArray, b: FloatArray): FloatArray {
            val o = FloatArray(16)
            for (c in 0 until 4) for (r in 0 until 4) {
                var s = 0f
                for (k in 0 until 4) s += a[k * 4 + r] * b[c * 4 + k]
                o[c * 4 + r] = s
            }
            return o
        }

        // Reads an accessor as floats (applies "normalized" for integer types)
        fun read(acc: Int): Pair<FloatArray, Int> {
            val a = j.getJSONArray("accessors").getJSONObject(acc)
            val n = a.getInt("count")
            val comps = when (a.getString("type")) { "SCALAR" -> 1; "VEC2" -> 2; "VEC3" -> 3; "VEC4" -> 4; "MAT4" -> 16; else -> throw Exception("Unsupported data") }
            val ct = a.getInt("componentType")
            val csz = when (ct) { 5120, 5121 -> 1; 5122, 5123 -> 2; else -> 4 }
            val out = FloatArray(n * comps)
            if (!a.has("bufferView")) return out to comps
            val bv = j.getJSONArray("bufferViews").getJSONObject(a.getInt("bufferView"))
            val base = bv.optInt("byteOffset", 0) + a.optInt("byteOffset", 0)
            val stride = bv.optInt("byteStride", 0).let { if (it > 0) it else comps * csz }
            val norm = a.optBoolean("normalized", false)
            for (i in 0 until n) for (c in 0 until comps) {
                val p = base + i * stride + c * csz
                var v = when (ct) {
                    5120 -> buf.get(p).toFloat()
                    5121 -> (buf.get(p).toInt() and 0xFF).toFloat()
                    5122 -> buf.getShort(p).toFloat()
                    5123 -> (buf.getShort(p).toInt() and 0xFFFF).toFloat()
                    5125 -> (buf.getInt(p).toLong() and 0xFFFFFFFFL).toFloat()
                    else -> buf.getFloat(p)
                }
                if (norm) v = when (ct) { 5120 -> max(v / 127f, -1f); 5121 -> v / 255f; 5122 -> max(v / 32767f, -1f); 5123 -> v / 65535f; else -> v }
                out[i * comps + c] = v
            }
            return out to comps
        }

        fun image(texIdx: Int): Triple<IntArray, Int, Int>? = images.getOrPut(texIdx) {
            try {
                val tex = j.getJSONArray("textures").getJSONObject(texIdx)
                val img = j.getJSONArray("images").getJSONObject(tex.getInt("source"))
                if (!img.has("bufferView")) return@getOrPut null
                val bv = j.getJSONArray("bufferViews").getJSONObject(img.getInt("bufferView"))
                val o = bv.optInt("byteOffset", 0); val l = bv.getInt("byteLength")
                val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bin, o, l, opt)
                var ss = 1
                while (opt.outWidth / ss > 1024 || opt.outHeight / ss > 1024) ss *= 2
                val bmp = BitmapFactory.decodeByteArray(bin, o, l, BitmapFactory.Options().apply { inSampleSize = ss }) ?: return@getOrPut null
                val px = IntArray(bmp.width * bmp.height)
                bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                Triple(px, bmp.width, bmp.height)
            } catch (e: Exception) { null }
        }

        fun addMesh(mi: Int, m: FloatArray) {
            val mesh = j.getJSONArray("meshes").getJSONObject(mi)
            val ps = mesh.optJSONArray("primitives") ?: return
            for (k in 0 until ps.length()) {
                val p = ps.getJSONObject(k)
                if (p.optInt("mode", 4) != 4) continue
                val at = p.getJSONObject("attributes")
                if (!at.has("POSITION")) continue
                val src = read(at.getInt("POSITION")).first
                val nv = src.size / 3
                val pos = FloatArray(nv * 3)
                for (i in 0 until nv) {
                    val x = src[i * 3]; val y = src[i * 3 + 1]; val z = src[i * 3 + 2]
                    pos[i * 3] = m[0] * x + m[4] * y + m[8] * z + m[12]
                    pos[i * 3 + 1] = m[1] * x + m[5] * y + m[9] * z + m[13]
                    pos[i * 3 + 2] = m[2] * x + m[6] * y + m[10] * z + m[14]
                }
                val idx = if (p.has("indices")) read(p.getInt("indices")).first.let { f -> IntArray(f.size) { f[it].toInt() } }
                else IntArray(nv) { it }
                val tri = idx.size / 3 * 3
                val ix = if (tri == idx.size) idx else idx.copyOf(tri)
                for (v in ix) if (v < 0 || v >= nv) throw Exception("Model data is damaged")
                val nrm = FloatArray(nv * 3)
                if (at.has("NORMAL")) {
                    val s = read(at.getInt("NORMAL")).first
                    for (i in 0 until nv) {
                        val x = s[i * 3]; val y = s[i * 3 + 1]; val z = s[i * 3 + 2]
                        nrm[i * 3] = m[0] * x + m[4] * y + m[8] * z
                        nrm[i * 3 + 1] = m[1] * x + m[5] * y + m[9] * z
                        nrm[i * 3 + 2] = m[2] * x + m[6] * y + m[10] * z
                    }
                } else {
                    var t = 0
                    while (t < ix.size) {
                        val a = ix[t] * 3; val b = ix[t + 1] * 3; val c = ix[t + 2] * 3
                        val ux = pos[b] - pos[a]; val uy = pos[b + 1] - pos[a + 1]; val uz = pos[b + 2] - pos[a + 2]
                        val vx = pos[c] - pos[a]; val vy = pos[c + 1] - pos[a + 1]; val vz = pos[c + 2] - pos[a + 2]
                        val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
                        for (q in intArrayOf(a, b, c)) { nrm[q] += nx; nrm[q + 1] += ny; nrm[q + 2] += nz }
                        t += 3
                    }
                }
                for (i in 0 until nv) {
                    val l = sqrt(nrm[i * 3] * nrm[i * 3] + nrm[i * 3 + 1] * nrm[i * 3 + 1] + nrm[i * 3 + 2] * nrm[i * 3 + 2])
                    if (l > 1e-8f) { nrm[i * 3] /= l; nrm[i * 3 + 1] /= l; nrm[i * 3 + 2] /= l }
                }
                var cr = .8f; var cg = .8f; var cb = .8f
                var tex: Triple<IntArray, Int, Int>? = null
                var uv: FloatArray? = null
                if (p.has("material")) {
                    val mats = j.optJSONArray("materials")
                    val mat = mats?.optJSONObject(p.getInt("material"))
                    val pbr = mat?.optJSONObject("pbrMetallicRoughness")
                    val f: JSONArray? = pbr?.optJSONArray("baseColorFactor")
                    if (f != null && f.length() >= 3) { cr = f.getDouble(0).toFloat(); cg = f.getDouble(1).toFloat(); cb = f.getDouble(2).toFloat() }
                    else if (pbr != null) { cr = 1f; cg = 1f; cb = 1f }
                    val bt = pbr?.optJSONObject("baseColorTexture")
                    if (bt != null && bt.optInt("texCoord", 0) == 0 && at.has("TEXCOORD_0")) {
                        tex = image(bt.getInt("index"))
                        if (tex != null) uv = read(at.getInt("TEXCOORD_0")).first
                    }
                }
                list.add(Prim(pos, nrm, uv, ix, cr, cg, cb, tex?.first, tex?.second ?: 0, tex?.third ?: 0))
            }
        }

        // Centre the model and scale it to fit a unit sphere
        fun finish(): GlbModel {
            var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var z0 = Float.MAX_VALUE
            var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
            for (p in list) for (i in 0 until p.pos.size / 3) {
                x0 = min(x0, p.pos[i * 3]); x1 = max(x1, p.pos[i * 3])
                y0 = min(y0, p.pos[i * 3 + 1]); y1 = max(y1, p.pos[i * 3 + 1])
                z0 = min(z0, p.pos[i * 3 + 2]); z1 = max(z1, p.pos[i * 3 + 2])
            }
            val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2; val cz = (z0 + z1) / 2
            // Z-up exports are much taller along Z than Y: start them upright
            val guess = if ((z1 - z0) > (y1 - y0) * 1.25f && (z1 - z0) >= (x1 - x0)) 1 else 0
            var rad = 1e-6f
            for (p in list) for (i in 0 until p.pos.size / 3) {
                val dx = p.pos[i * 3] - cx; val dy = p.pos[i * 3 + 1] - cy; val dz = p.pos[i * 3 + 2] - cz
                rad = max(rad, sqrt(dx * dx + dy * dy + dz * dz))
            }
            for (p in list) for (i in 0 until p.pos.size / 3) {
                p.pos[i * 3] = (p.pos[i * 3] - cx) / rad
                p.pos[i * 3 + 1] = (p.pos[i * 3 + 1] - cy) / rad
                p.pos[i * 3 + 2] = (p.pos[i * 3 + 2] - cz) / rad
            }
            return GlbModel(list, guess)
        }
    }

    // ---- Rendering (call from one background thread) ----
    private val bitmaps = Array(BUFFERS) { Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888) }
    private var next = 0
    private val px = IntArray(SIZE * SIZE)
    private val zb = FloatArray(SIZE * SIZE)
    private val maxV = prims.maxOf { it.pos.size / 3 }
    private val sx = FloatArray(maxV); private val sy = FloatArray(maxV); private val sz = FloatArray(maxV)
    private val dl = FloatArray(maxV)

    // orient: 0 as-is, 1 Z-up, 2 -Z-up, 3 upside down, 4 X-up, 5 -X-up
    fun render(yaw: Float, orient: Int = 0, pitch: Float = .3f): Bitmap {
        val o = when (orient) {
            1 -> floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, -1f, 0f)
            2 -> floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
            3 -> floatArrayOf(1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, -1f)
            4 -> floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
            5 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 0f, 0f, 1f)
            else -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        }
        java.util.Arrays.fill(px, 0)
        java.util.Arrays.fill(zb, -1e9f)
        val cy = cos(yaw); val sy0 = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
        val half = SIZE / 2f; val sc = half * .92f
        // light direction in view space (towards the light)
        var lx = -.45f; var ly = .6f; var lz = .75f
        val ll = sqrt(lx * lx + ly * ly + lz * lz); lx /= ll; ly /= ll; lz /= ll
        for (pr in prims) {
            val nv = pr.pos.size / 3
            for (i in 0 until nv) {
                val qx = pr.pos[i * 3]; val qy = pr.pos[i * 3 + 1]; val qz = pr.pos[i * 3 + 2]
                val x = o[0] * qx + o[1] * qy + o[2] * qz; val y = o[3] * qx + o[4] * qy + o[5] * qz; val z = o[6] * qx + o[7] * qy + o[8] * qz
                val x1 = cy * x + sy0 * z; val z1 = -sy0 * x + cy * z
                val y2 = cp * y - sp * z1; val z2 = sp * y + cp * z1
                sx[i] = half + x1 * sc; sy[i] = half - y2 * sc; sz[i] = z2
                val mx = pr.nrm[i * 3]; val my = pr.nrm[i * 3 + 1]; val mz = pr.nrm[i * 3 + 2]
                val nx = o[0] * mx + o[1] * my + o[2] * mz; val ny = o[3] * mx + o[4] * my + o[5] * mz; val nz = o[6] * mx + o[7] * my + o[8] * mz
                val n1 = cy * nx + sy0 * nz; val nz1 = -sy0 * nx + cy * nz
                val ny2 = cp * ny - sp * nz1; val nz2 = sp * ny + cp * nz1
                dl[i] = n1 * lx + ny2 * ly + nz2 * lz
            }
            val ix = pr.idx
            var t = 0
            while (t < ix.size) {
                tri(pr, ix[t], ix[t + 1], ix[t + 2])
                t += 3
            }
        }
        val bmp = bitmaps[next]; next = (next + 1) % BUFFERS
        bmp.setPixels(px, 0, SIZE, 0, 0, SIZE, SIZE)
        return bmp
    }

    private fun tri(pr: Prim, a: Int, b: Int, c: Int) {
        val x0 = sx[a]; val y0 = sy[a]; val x1 = sx[b]; val y1 = sy[b]; val x2 = sx[c]; val y2 = sy[c]
        val area = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0)
        if (abs(area) < 1e-4f) return
        val minX = max(0, floor(min(x0, min(x1, x2))).toInt()); val maxX = min(SIZE - 1, floor(max(x0, max(x1, x2))).toInt())
        val minY = max(0, floor(min(y0, min(y1, y2))).toInt()); val maxY = min(SIZE - 1, floor(max(y0, max(y1, y2))).toInt())
        if (minX > maxX || minY > maxY) return
        val flip = if (area < 0f) 1f else -1f   // back faces get their light flipped
        val i0 = .38f + .62f * max(0f, dl[a] * flip); val i1 = .38f + .62f * max(0f, dl[b] * flip); val i2 = .38f + .62f * max(0f, dl[c] * flip)
        val z0 = sz[a]; val z1 = sz[b]; val z2 = sz[c]
        val inv = 1f / area
        val uv = pr.uv; val tex = pr.tex
        val u0 = if (uv != null) uv[a * 2] else 0f; val v0 = if (uv != null) uv[a * 2 + 1] else 0f
        val u1 = if (uv != null) uv[b * 2] else 0f; val v1 = if (uv != null) uv[b * 2 + 1] else 0f
        val u2 = if (uv != null) uv[c * 2] else 0f; val v2 = if (uv != null) uv[c * 2 + 1] else 0f
        for (y in minY..maxY) {
            val py = y + .5f
            for (x in minX..maxX) {
                val pxl = x + .5f
                val w0 = ((x1 - pxl) * (y2 - py) - (y1 - py) * (x2 - pxl)) * inv
                val w1 = ((x2 - pxl) * (y0 - py) - (y2 - py) * (x0 - pxl)) * inv
                val w2 = 1f - w0 - w1
                if (w0 < -1e-3f || w1 < -1e-3f || w2 < -1e-3f) continue
                val z = w0 * z0 + w1 * z1 + w2 * z2
                val o = y * SIZE + x
                if (z <= zb[o]) continue
                val li = w0 * i0 + w1 * i1 + w2 * i2
                var r = pr.r; var g = pr.g; var bl = pr.b
                if (tex != null) {
                    val u = w0 * u0 + w1 * u1 + w2 * u2; val v = w0 * v0 + w1 * v1 + w2 * v2
                    val tx = ((u - floor(u)) * pr.tw).toInt().coerceIn(0, pr.tw - 1)
                    val ty = ((v - floor(v)) * pr.th).toInt().coerceIn(0, pr.th - 1)
                    val tc = tex[ty * pr.tw + tx]
                    if ((tc ushr 24) < 40) continue
                    r *= ((tc shr 16) and 0xFF) / 255f; g *= ((tc shr 8) and 0xFF) / 255f; bl *= (tc and 0xFF) / 255f
                }
                zb[o] = z
                val ri = (r * li * 255f).toInt().coerceIn(0, 255)
                val gi = (g * li * 255f).toInt().coerceIn(0, 255)
                val bi = (bl * li * 255f).toInt().coerceIn(0, 255)
                px[o] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }
    }
}
