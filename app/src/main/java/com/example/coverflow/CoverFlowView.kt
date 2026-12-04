package com.example.coverflow

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class Item(val pkg: String, val label: String, val icon: Bitmap, val album: Bitmap, val cover: Bitmap?)

class CoverFlowView(ctx: Context) : View(ctx) {
    var items: List<Item> = emptyList()
        set(v) {
            field = v
            pos = pos.coerceIn(0f, max(0, v.size - 1).toFloat())
            lastIdx = pos.roundToInt()
            invalidate()
            onSelect(v.getOrNull(lastIdx))
        }
    var style = 0
        set(v) { field = v; invalidate() }
    var mode = 0
        set(v) { field = v; invalidate() }
    var fx = true
        set(v) { field = v; invalidate() }
    var bgA = 0xFF30303A.toInt()
        set(v) { field = v; invalidate() }
    var bgB = 0xFF050507.toInt()
        set(v) { field = v; invalidate() }
    var bgImage: Bitmap? = null
        set(v) { field = v; invalidate() }
    var emptyHint = ""
    var typeface: Typeface? = null
        set(t) { field = t; txt.typeface = t; mark.typeface = t; xt.typeface = t; invalidate() }
    var modelOrient = 0
    var model: GlbModel? = null
        set(m) { field = m; modelBmp = null; invalidate() }
    var onLaunch: (Item) -> Unit = {}
    var onLong: (Item) -> Unit = {}
    var onTick: () -> Unit = {}
    var onSelect: (Item?) -> Unit = {}
    val hud = Hud(this)

    private var pos = 0f
    private var lastIdx = -1
    private var anim: ValueAnimator? = null
    private var handled = false
    private val tau = 6.2831855f
    private val cam = Camera().apply { setLocation(0f, 0f, -20f) }
    private val m = Matrix()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val mask = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 46f; isFakeBoldText = true; alpha = 235 }
    private val bg = Paint()
    private val dim = Paint().apply { color = 0x99000000.toInt() }
    private val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillP = Paint(Paint.ANTI_ALIAS_FLAG)

    // ---- Hover preview: faded, soft game art behind everything ----
    private var hoverBmp: Bitmap? = null
    private var hoverA = 0f
    private var hoverAnim: ValueAnimator? = null

    fun showHover(b: Bitmap?) {
        hoverAnim?.cancel()
        if (b != null) {
            hoverBmp = Bitmap.createScaledBitmap(b, max(8, b.width / 24), max(8, b.height / 24), true)
            hoverAnim = ValueAnimator.ofFloat(hoverA, 1f).apply {
                duration = 900
                addUpdateListener { hoverA = it.animatedValue as Float; invalidate() }
                start()
            }
        } else {
            hoverAnim = ValueAnimator.ofFloat(hoverA, 0f).apply {
                duration = 300
                addUpdateListener { hoverA = it.animatedValue as Float; invalidate() }
                start()
            }
        }
    }

    // ---- Flow effects: glows, waves, particles ----
    private class Pt(var x: Float, var y: Float, val r: Float, val sp: Float, val ph: Float, val ci: Int)
    private val pts = ArrayList<Pt>()
    private val rnd = java.util.Random(7)
    private val palette = intArrayOf(0xFF4DE8FF.toInt(), 0xFF2F7BFF.toInt(), 0xFFA35CFF.toInt())
    private val glow: Bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).also {
        val g = Paint().apply {
            shader = RadialGradient(32f, 32f, 32f, intArrayOf(0xFFFFFFFF.toInt(), 0x66FFFFFF, 0x00FFFFFF), floatArrayOf(0f, .3f, 1f), Shader.TileMode.CLAMP)
        }
        Canvas(it).drawCircle(32f, 32f, 32f, g)
    }
    private val glowP = palette.map { col ->
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { colorFilter = PorterDuffColorFilter(col, PorterDuff.Mode.SRC_IN) }
    }
    private val wave = Path()
    private val waveP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val waveLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f }
    private var waveShader: Shader? = null
    private var tNow = 0f
    private var lastNs = 0L

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        pts.clear()
        val k = h / 540f
        for (i in 0 until 55) {
            pts.add(Pt(rnd.nextFloat() * w, rnd.nextFloat() * h, (1.5f + rnd.nextFloat() * 4.5f) * k, (10 + rnd.nextFloat() * 30) * k, rnd.nextFloat() * tau, rnd.nextInt(3)))
        }
        waveShader = LinearGradient(0f, 0f, w.toFloat(), 0f, intArrayOf(palette[0], palette[1], palette[2]), null, Shader.TileMode.CLAMP)
    }

    private fun tick(): Float {
        val ns = System.nanoTime()
        val dt = if (lastNs == 0L) 0f else min(.05f, (ns - lastNs) / 1e9f)
        lastNs = ns; tNow += dt
        return dt
    }

    private fun drawFx(c: Canvas, w: Float, h: Float, waves: Boolean = true) {
        val dt = tick()
        for (j in 0..2) {
            val bx = w * (.2f + .3f * j) + sin(tNow * .15f + j * 2f) * w * .08f
            val by = h * (.3f + .25f * (j % 2)) + sin(tNow * .12f + j) * h * .06f
            val rad = max(w, h) * .38f
            glowP[j].alpha = 55
            c.drawBitmap(glow, null, RectF(bx - rad, by - rad, bx + rad, by + rad), glowP[j])
        }
        if (waves) for (k in 0..1) {
            val base = h * (.78f + .08f * k)
            val amp = h * (.05f + .02f * k)
            wave.reset()
            var x = 0f
            var first = true
            while (x <= w + 30f) {
                val y = base + sin(x / w * 5.2f + tNow * (.5f + .2f * k) + k * 1.7f) * amp
                if (first) { wave.moveTo(x, y); first = false } else wave.lineTo(x, y)
                x += 30f
            }
            waveLine.shader = waveShader; waveLine.alpha = 90 - 30 * k
            c.drawPath(wave, waveLine)
            wave.lineTo(w + 30f, h); wave.lineTo(0f, h); wave.close()
            waveP.shader = waveShader; waveP.alpha = 34 - 10 * k
            c.drawPath(wave, waveP)
        }
        for (pt in pts) {
            pt.y -= pt.sp * dt
            if (pt.y < -20f) { pt.y = h + 20f; pt.x = rnd.nextFloat() * w }
            val px = pt.x + sin(tNow * .6f + pt.ph) * 14f
            val tw = .55f + .45f * sin(tNow * 1.6f + pt.ph)
            val r = pt.r * 5f
            glowP[pt.ci].alpha = (230 * tw).toInt().coerceIn(30, 255)
            c.drawBitmap(glow, null, RectF(px - r, pt.y - r, px + r, pt.y + r), glowP[pt.ci])
        }
    }

    private fun s() = min(width * .55f, height * .42f)
    private fun step() = if (mode == 0) xmbStep() else s() * .3f

    private fun tickCheck() {
        val i = pos.roundToInt()
        if (i != lastIdx) {
            if (lastIdx != -1) onTick()
            lastIdx = i
            onSelect(items.getOrNull(i))
        }
    }

    private fun snap(target: Float) {
        val t = target.roundToInt().coerceIn(0, max(0, items.size - 1)).toFloat()
        anim?.cancel()
        anim = ValueAnimator.ofFloat(pos, t).apply {
            duration = 240; interpolator = DecelerateInterpolator()
            addUpdateListener { pos = it.animatedValue as Float; tickCheck(); invalidate() }
            start()
        }
    }

    fun move(d: Int) { snap(pos.roundToInt() + d.toFloat()) }
    fun goTo(i: Int) {
        anim?.cancel(); pos = i.coerceIn(0, max(0, items.size - 1)).toFloat()
        lastIdx = pos.roundToInt(); invalidate(); onSelect(items.getOrNull(lastIdx))
    }
    fun current(): Item? = items.getOrNull(pos.roundToInt())
    fun launchCurrent() { current()?.let(onLaunch) }

    private val gd = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { anim?.cancel(); handled = false; return true }
        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            pos = (pos + (if (mode == 0) dy else dx) / step()).coerceIn(0f, max(0, items.size - 1).toFloat()); tickCheck(); invalidate(); return true
        }
        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            handled = true; snap(pos - (if (mode == 0) vy else vx) / step() * .15f); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            handled = true
            if (mode == 0) { xmbTap(e.x, e.y); return true }
            val cx = width / 2f
            if (abs(e.x - cx) < s() / 2) launchCurrent()
            else snap(pos + if (e.x < cx) -1 else 1)
            return true
        }
        override fun onLongPress(e: MotionEvent) { handled = true; current()?.let(onLong) }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        gd.onTouchEvent(e)
        if (e.action == MotionEvent.ACTION_UP && !handled) snap(pos)
        return true
    }

    private fun artOf(i: Item) = when (style) { 1 -> i.album; 2 -> i.cover ?: i.album; else -> i.icon }
    private fun aspOf(i: Item): Float {
        val cv = i.cover
        return if (style == 2 && cv != null) (cv.width.toFloat() / cv.height).coerceIn(.5f, 1f) else 1f
    }
    private fun order() = items.indices.sortedByDescending { abs(it - pos) }

    private fun tile(c: Canvas, i: Item, cx: Float, cy: Float, size: Float, alpha: Int, border: Int, bw: Float) {
        val half = size * aspOf(i) / 2
        val r = RectF(cx - half, cy - size / 2, cx + half, cy + size / 2)
        p.alpha = alpha; c.drawBitmap(artOf(i), null, r, p); p.alpha = 255
        val a = Color.alpha(border)
        if (a > 8 && bw > 0f) {
            bp.strokeWidth = bw * 3; bp.color = Color.argb(a / 3, Color.red(border), Color.green(border), Color.blue(border))
            c.drawRect(r, bp)
            bp.strokeWidth = bw; bp.color = border
            c.drawRect(r, bp)
        }
    }

    // Tile with slight 3D turn, soft reflection and a gradient glow border when selected
    private fun tile3d(c: Canvas, i: Item, cx: Float, cy: Float, size: Float, alpha: Int, rot: Float, z: Float, near: Float, refl: Boolean = true) {
        val half = size * aspOf(i) / 2
        val r = RectF(-half, -size / 2, half, size / 2)
        cam.save(); cam.translate(0f, 0f, z); cam.rotateY(rot); cam.getMatrix(m); cam.restore()
        m.postTranslate(cx, cy)
        c.save(); c.concat(m)
        p.alpha = alpha; c.drawBitmap(artOf(i), null, r, p); p.alpha = 255
        val art = artOf(i); val n = if (refl) 12 else 0; val frac = .3f
        c.save(); c.translate(0f, 2 * r.bottom); c.scale(1f, -1f)
        for (k in 0 until n) {
            val src = Rect(0, (art.height * (1f - (k + 1) * frac / n)).toInt(), art.width, (art.height * (1f - k * frac / n)).toInt())
            val dst = RectF(r.left, r.bottom - (k + 1) * size * frac / n, r.right, r.bottom - k * size * frac / n)
            p.alpha = (alpha * .4f * (1f - k / n.toFloat())).toInt().coerceIn(0, 255)
            c.drawBitmap(art, src, dst, p)
        }
        p.alpha = 255
        c.restore()
        if (near > .05f) {
            val a = (255 * near).toInt()
            bp.shader = LinearGradient(r.left, r.top, r.right, r.bottom, palette[0], palette[2], Shader.TileMode.CLAMP)
            bp.strokeWidth = size * .05f; bp.alpha = a / 4; c.drawRect(r, bp)
            bp.strokeWidth = size * .016f; bp.alpha = a; c.drawRect(r, bp)
            bp.shader = null
        }
        c.restore()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        bg.shader = if (mode == 0) {
            val ev = ArgbEvaluator()
            val mid = ev.evaluate(.3f, bgB, bgA) as Int
            val low = ev.evaluate(.4f, bgA, 0xFF000000.toInt()) as Int
            LinearGradient(0f, 0f, 0f, h, intArrayOf(bgB, mid, low), floatArrayOf(0f, .6f, 1f), Shader.TileMode.CLAMP)
        } else RadialGradient(w / 2, h * .35f, max(w, h) * .8f, bgA, bgB, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, bg)
        val bi = bgImage
        if (bi != null) {
            val sc = max(w / bi.width, h / bi.height)
            val dw = bi.width * sc; val dh = bi.height * sc
            c.drawBitmap(bi, null, RectF((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2), p)
            c.drawRect(0f, 0f, w, h, dim)
        }
        val hb = hoverBmp
        if (mode != 0 && hb != null && hoverA > .01f) {
            val sc = max(w / hb.width, h / hb.height)
            val dw = hb.width * sc; val dh = hb.height * sc
            p.alpha = (hoverA * 130).toInt().coerceIn(0, 255)
            c.drawBitmap(hb, null, RectF((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2), p)
            p.alpha = 255
        }
        if (mode == 0) {
            if (fx) drawFx(c, w, h, false)
            if (bgImage == null) xmbWaves(c, w, h)
        } else {
            if (fx) drawFx(c, w, h)
            c.drawText("flow", 48f, 100f, mark)
        }
        hud.draw(c, w, h)
        if (items.isEmpty()) {
            txt.textSize = 44f; txt.alpha = 160
            emptyHint.split("\n").forEachIndexed { i, l -> c.drawText(l, w / 2, h / 2 + i * 60f, txt) }
            txt.alpha = 255
            if (fx) postInvalidateOnAnimation()
            return
        }
        when (mode) { 1 -> flow(c, w, h); 2 -> blades(c, w, h); 3 -> switchRow(c, w, h); else -> flowXmb(c, w, h) }
        val cur = items[pos.roundToInt().coerceIn(0, items.size - 1)]
        val hint = "A / tap: launch · X / long-press: game options · Start: settings"
        if (mode == 0) {
            txt.textSize = 30f; txt.alpha = 110
            c.drawText(hint, w / 2, h * .96f, txt)
        } else {
            txt.textSize = 58f; c.drawText(cur.label, w / 2, h * .86f, txt)
            txt.textSize = 34f; txt.alpha = 140
            c.drawText(hint, w / 2, h * .86f + 60f, txt)
        }
        txt.alpha = 255
        if (fx || (mode == 0 && model != null)) postInvalidateOnAnimation()
    }

    // ---- Default "Flow": PSP-style XMB (icon row on top, selected game listed underneath) ----
    private val xp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val xl = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }
    private val xt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    // Vertical list on the left, model (or big icon) and name on the right
    private fun xmbStep() = height * .17f
    private fun xmbCol() = width * .1f
    private fun xmbY(d: Float) = height * .5f + d * xmbStep() + d.coerceIn(-1f, 1f) * height * .04f
    private fun xmbSize(near: Float) = height * (.095f + .06f * near)

    private fun xmbTap(x: Float, y: Float) {
        if (x > width * .46f) { launchCurrent(); return }
        var best = -1; var bd = Float.MAX_VALUE
        for (i in items.indices) {
            val d = i - pos
            val dy = abs(y - xmbY(d))
            if (dy < bd && dy < xmbSize(1f - min(1f, abs(d))) * .75f) { bd = dy; best = i }
        }
        if (best < 0) return
        if (best == pos.roundToInt()) launchCurrent() else snap(best.toFloat())
    }

    private fun xmbWaves(c: Canvas, w: Float, h: Float) {
        for (k in 0..2) {
            val base = h * (.58f + .09f * k)
            val amp = h * (.035f + .012f * k)
            wave.reset()
            var x = 0f
            var first = true
            while (x <= w + 20f) {
                val y = base + sin(x / w * (2.4f + .5f * k) + tNow * (.35f + .1f * k) + k * 1.9f) * amp
                if (first) { wave.moveTo(x, y); first = false } else wave.lineTo(x, y)
                x += 20f
            }
            xl.strokeWidth = max(2f, h * .004f); xl.alpha = 70 - 20 * k
            c.drawPath(wave, xl)
            wave.lineTo(w + 20f, h); wave.lineTo(0f, h); wave.close()
            xp.alpha = 20 - 5 * k
            c.drawPath(wave, xp)
        }
    }

    private var modelBmp: Bitmap? = null
    private val modelBusy = AtomicBoolean(false)
    private val modelExec = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } }

    private fun requestModelFrame() {
        val m = model ?: return
        if (!modelBusy.compareAndSet(false, true)) return
        val ori = modelOrient
        val yaw = ((System.nanoTime() / 1_000_000L) % 18000L) / 18000f * tau
        modelExec.execute {
            try { val b = m.render(yaw, ori); if (model === m) modelBmp = b } catch (e: Exception) { }
            finally { modelBusy.set(false) }
        }
    }

    private fun drawModel(c: Canvas, cx: Float, cy: Float, box: Float) {
        requestModelFrame()
        val b = modelBmp ?: return
        fillP.color = 0x30000000
        c.drawOval(RectF(cx - box * .34f, cy + box * .40f, cx + box * .34f, cy + box * .50f), fillP)
        c.drawBitmap(b, null, RectF(cx - box / 2, cy - box / 2, cx + box / 2, cy + box / 2), p)
    }

    private fun flowXmb(c: Canvas, w: Float, h: Float) {
        val colX = xmbCol(); val rx = w * .7f
        xt.setShadowLayer(h * .006f, 0f, h * .002f, 0x66000000)
        val idx = pos.roundToInt().coerceIn(0, items.size - 1)
        val a = 1f - min(1f, abs(pos - idx) * 2f)

        // Right side: the game's 3D model (or its big icon) with the name underneath
        if (model != null) drawModel(c, rx, h * .46f, h * .52f)
        else if (a > .02f) tile3d(c, items[idx], rx, h * .45f, h * .36f, (255 * a).toInt(), 0f, 0f, 1f, false)
        if (a > .02f) {
            val cur = items[idx]
            val avail = w * .44f
            xt.textAlign = Paint.Align.CENTER; xt.textSize = h * .07f
            val tw = xt.measureText(cur.label)
            if (tw > avail) xt.textSize *= avail / tw
            xt.alpha = (255 * a).toInt()
            c.drawText(cur.label, rx, h * .82f, xt)
            xt.textSize = h * .042f; xt.alpha = (190 * a).toInt()
            c.drawText("${idx + 1} of ${items.size}", rx, h * .885f, xt)
        }

        // Left side: vertical list of games
        for (i in order()) {
            val d = i - pos
            if (abs(d) > 4) continue
            val near = 1f - min(1f, abs(d))
            val y = xmbY(d); val size = xmbSize(near)
            if (y < -size || y > h + size) continue
            if (near > .02f) {
                val r = size * .95f
                p.alpha = (110 * near).toInt()
                c.drawBitmap(glow, null, RectF(colX - r, y - r, colX + r, y + r), p)
                p.alpha = 255
            }
            tile3d(c, items[i], colX, y, size, (150 + 105 * near).toInt(), 0f, 0f, near, false)
            val lx = colX + size / 2 + w * .02f
            xt.textAlign = Paint.Align.LEFT; xt.textSize = h * (.04f + .02f * near)
            val tw = xt.measureText(items[i].label)
            val avail = w * .44f - lx
            if (tw > avail) xt.textSize *= avail / tw
            xt.alpha = (140 + 115 * near).toInt()
            c.drawText(items[i].label, lx, y + xt.textSize * .35f, xt)
        }
        xt.clearShadowLayer()
    }

    // Classic Cover Flow
    private fun flow(c: Canvas, w: Float, h: Float) {
        val s = s(); val cy = h * .42f
        mask.shader = LinearGradient(0f, s, 0f, s * 1.6f, 0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        for (i in order()) {
            val d = i - pos
            if (abs(d) > 5) continue
            val item = items[i]
            val bmp = artOf(item)
            val bw = s * aspOf(item)
            val rect = RectF((s - bw) / 2, 0f, (s + bw) / 2, s)
            val t = d.coerceIn(-1f, 1f)
            val x = w / 2 + t * s * .62f + (d - t) * s * .28f
            cam.save(); cam.translate(0f, 0f, abs(t) * s * .35f); cam.rotateY(-t * 62f); cam.getMatrix(m); cam.restore()
            m.preTranslate(-s / 2, -s / 2); m.postTranslate(x, cy)
            c.save(); c.concat(m)
            c.drawBitmap(bmp, null, rect, p)
            val layer = c.saveLayer(0f, s, s, s * 1.6f, null)
            c.save(); c.translate(0f, 2 * s); c.scale(1f, -1f); c.drawBitmap(bmp, null, rect, p); c.restore()
            c.drawRect(0f, s, s, s * 1.6f, mask)
            c.restoreToCount(layer)
            c.restore()
        }
    }

    private fun blades(c: Canvas, w: Float, h: Float) {
        val s = s(); val cy = h * .45f; val ph = s * 1.2f
        for (i in order()) {
            val d = i - pos
            if (abs(d) > 6) continue
            val near = 1f - min(1f, abs(d))
            val pw = s * (.55f + .5f * near)
            val x = w / 2 + d * s * .6f + d.coerceIn(-1f, 1f) * s * .25f
            val r = RectF(x - pw / 2, cy - ph / 2, x + pw / 2, cy + ph / 2)
            fillP.color = Color.argb((90 + 70 * near).toInt(), 0, 0, 0)
            c.drawRoundRect(r, 18f, 18f, fillP)
            bp.strokeWidth = 3f; bp.color = Color.argb((90 + 165 * near).toInt(), 139, 197, 63)
            c.drawRoundRect(r, 18f, 18f, bp)
            tile(c, items[i], x, cy - ph * .06f, pw * .78f, (140 + 115 * near).toInt(), 0, 0f)
        }
    }

    private fun switchRow(c: Canvas, w: Float, h: Float) {
        val t = min(h * .26f, w * .17f); val cy = h * .45f
        for (i in order()) {
            val d = i - pos
            if (abs(d) > 7) continue
            val near = 1f - min(1f, abs(d))
            val x = w / 2 + d * t * 1.12f + d.coerceIn(-1f, 1f) * t * .06f
            tile(c, items[i], x, cy - near * t * .06f, t * (1f + .12f * near), (170 + 85 * near).toInt(), Color.argb((255 * near).toInt(), 0, 195, 227), 8f)
        }
        val k = min(items.size, 15)
        val sel = if (items.size > 1) (pos / (items.size - 1) * (k - 1)).roundToInt() else 0
        for (j in 0 until k) {
            fillP.color = Color.argb(if (j == sel) 255 else 90, 255, 255, 255)
            c.drawCircle(w / 2 + (j - (k - 1) / 2f) * 34f, h * .72f, if (j == sel) 9f else 6f, fillP)
        }
    }
}
