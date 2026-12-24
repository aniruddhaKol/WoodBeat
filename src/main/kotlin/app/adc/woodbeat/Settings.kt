package app.adc.woodbeat

import android.content.Context
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.Gravity
import android.view.MotionEvent
import android.view.View

/**
 * Display colour: everything that is lit LCD green by default — digits, titles, spectrum, playlist text,
 * the playing row (bar + its brighter text), lit tab and toggle LEDs.
 */
data class LcdColour(
    val name: String,
    val lcd: Int,      // normal lit text / segments
    val bright: Int,   // playing-row text, "stereo", lit LEDs
    val ghost: Int,    // unlit segments and grid
    val ledOff: Int,   // unlit toggle LEDs
    val bar: Int,      // playing-row bar
)

object LcdColours {
    /** Order matches the two colour rails in Settings (six per rail). */
    val all = listOf(
        LcdColour("LCD green", 0xFF3FE03F.toInt(), 0xFF9CFF7A.toInt(), 0xFF0E220E.toInt(), 0xFF2A4A22.toInt(), 0xFF1E4A12.toInt()),
        of("Ice blue", 0xFFB8ECFF.toInt()),
        of("Royal blue", 0xFF3F7DFF.toInt()),
        of("Amber", 0xFFFFA126.toInt()),
        of("Ivory", 0xFFF0EDE2.toInt()),
        of("Rose pink", 0xFFF987B8.toInt()),
        of("Yellow", 0xFFFFEE1C.toInt()),
        of("Teal", 0xFF1CC6C4.toInt()),
        of("Red", 0xFFFF4D45.toInt()),
        of("Mint", 0xFF9AF5D2.toInt()),
        of("Magenta", 0xFFD94BEA.toInt()),
        of("Lime", 0xFFC8F23A.toInt()),
    )

    /** Derives the dim and bright shades from the lit colour. */
    private fun of(name: String, lcd: Int) = LcdColour(
        name = name,
        lcd = lcd,
        bright = mix(lcd, 0xFFFFFFFF.toInt(), 0.5f),
        ghost = mix(0xFF000000.toInt(), lcd, 0.13f),
        ledOff = mix(0xFF000000.toInt(), lcd, 0.28f),
        bar = mix(0xFF000000.toInt(), lcd, 0.30f),
    )

    fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val x = (a shr shift) and 0xFF
            val y = (b shr shift) and 0xFF
            return (x + (y - x) * t).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private const val KEY = "lcd_colour2"
    private const val OLD_KEY = "lcd_colour"

    /** Old six colours (green, amber, copper, brass, oxblood, ivory) -> nearest of the new twelve. */
    private val OLD_TO_NEW = intArrayOf(0, 3, 3, 6, 8, 4)

    fun index(ctx: Context): Int {
        val p = Engine.prefs(ctx)
        if (!p.contains(KEY) && p.contains(OLD_KEY)) {
            val old = p.getInt(OLD_KEY, 0).coerceIn(0, OLD_TO_NEW.size - 1)
            p.edit().putInt(KEY, OLD_TO_NEW[old]).remove(OLD_KEY).apply()
        }
        return p.getInt(KEY, 0).coerceIn(0, all.size - 1)
    }

    /** Loads the saved colour into Colors (call before building views). */
    fun apply(ctx: Context) {
        val c = all[index(ctx)]
        Colors.LCD = c.lcd
        Colors.LCD_BRIGHT = c.bright
        Colors.LCD_GHOST = c.ghost
        Colors.LED_OFF = c.ledOff
        Colors.ROW_PLAYING = c.bar
    }

    fun set(ctx: Context, i: Int) {
        Engine.prefs(ctx).edit().putInt(KEY, i).apply()
        apply(ctx)
    }
}

/**
 * Colour picker: two copper-edged wooden rails with a screw at each end, six square swatches set into each rail's dark
 * channel; the chosen swatch sits in a raised frame. Copper, wood and frame art from the app skin.
 */
private class ColourRails(ctx: Context, val onPick: (Int) -> Unit) : View(ctx) {
    var chosen = 0
        set(v) {
            field = v
            invalidate()
        }

    private val perRail = 6
    private val rails get() = (LcdColours.all.size + perRail - 1) / perRail
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    private fun railH() = width * 0.15f

    private fun gap() = width * 0.03f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * 0.15f * rails + w * 0.03f * (rails - 1)).toInt()
        setMeasuredDimension(w, h)
    }

    /** Centre x, centre y and side of swatch i. */
    private fun cell(i: Int): Triple<Float, Float, Float> {
        val h = railH()
        val top = (i / perRail) * (h + gap())
        val left = h * 0.82f
        val pitch = (width - 2 * left) / perRail
        val s = minOf(pitch * 0.68f, h * 0.6f)
        val cx = left + pitch * (i % perRail + 0.5f)
        return Triple(cx, top + h / 2f, s)
    }

    override fun onDraw(c: Canvas) {
        for (r in 0 until rails) {
            drawRail(c, r * (railH() + gap()))
        }
        for (i in LcdColours.all.indices) {
            drawSwatch(c, i)
        }
    }

    // App palette: the copper bead of frame_raised / frame_inset, top to bottom
    private val copperStops = intArrayOf(
        0xFFFFF4D1.toInt(),
        0xFFF4A663.toInt(),
        0xFFD57842.toInt(),
        0xFFC46431.toInt(),
        0xFF501C03.toInt(),
    )
    private val copperPos = floatArrayOf(0f, 0.18f, 0.45f, 0.7f, 1f)
    private val woodShader = BitmapShader(Skin.bmp(ctx, R.drawable.wood_tile), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    private val inset = NineSlice(Skin.bmp(ctx, R.drawable.frame_inset), 40, 40, 40, 40, ctx.dp(8f), ctx.dp(8f))
    private val raised = NineSlice(Skin.bmp(ctx, R.drawable.frame_raised), 48, 48, 48, 48, ctx.dp(8f), ctx.dp(8f))

    private fun copper(top: Float, bottom: Float) =
        LinearGradient(0f, top, 0f, bottom, copperStops, copperPos, Shader.TileMode.CLAMP)

    /** Fill with a shader at full opacity (an earlier translucent colour would fade it). */
    private fun fill(shader: Shader) {
        paint.style = Paint.Style.FILL
        paint.color = 0xFF000000.toInt()
        paint.shader = shader
    }

    private fun drawRail(c: Canvas, top: Float) {
        val h = railH()
        val w = width.toFloat()
        val m = h * 0.04f
        // Drop shadow
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.color = 0x77000000
        rect.set(m, top + m * 2.4f, w - m, top + h)
        c.drawRoundRect(rect, h / 2f, h / 2f, paint)
        // Copper bead all round
        rect.set(m, top + m, w - m, top + h - m * 1.6f)
        val ph = rect.height()
        fill(copper(rect.top, rect.bottom))
        c.drawRoundRect(rect, ph / 2f, ph / 2f, paint)
        // Wood plate inside the bead, lit slightly from above
        val bead = ph * 0.085f
        val plate = RectF(rect.left + bead, rect.top + bead, rect.right - bead, rect.bottom - bead)
        val pr = plate.height() / 2f
        fill(woodShader)
        c.drawRoundRect(plate, pr, pr, paint)
        fill(LinearGradient(0f, plate.top, 0f, plate.bottom, 0x30FFE0B0, 0x40000000, Shader.TileMode.CLAMP))
        c.drawRoundRect(plate, pr, pr, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = context.dp(1f)
        paint.color = 0xFF2A0E02.toInt()
        c.drawRoundRect(plate, pr, pr, paint)
        c.drawRoundRect(rect, ph / 2f, ph / 2f, paint)
        // Dark channel: the same inset frame as the playlist
        inset.setBounds((h * 0.62f).toInt(), (rect.top + ph * 0.1f).toInt(), (w - h * 0.62f).toInt(), (rect.bottom - ph * 0.1f).toInt())
        inset.draw(c)
        // Copper screws
        val cy = rect.centerY()
        drawScrew(c, rect.left + ph * 0.36f, cy, ph * 0.15f)
        drawScrew(c, rect.right - ph * 0.36f, cy, ph * 0.15f)
    }

    private fun drawScrew(c: Canvas, x: Float, y: Float, r: Float) {
        fill(RadialGradient(
            x - r * 0.35f, y - r * 0.35f, r * 1.4f,
            intArrayOf(0xFFFFF4D1.toInt(), 0xFFF4A663.toInt(), 0xFFC46431.toInt(), 0xFF501C03.toInt()),
            floatArrayOf(0f, 0.25f, 0.6f, 1f),
            Shader.TileMode.CLAMP,
        ))
        c.drawCircle(x, y, r, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = context.dp(1f)
        paint.color = 0xFF2A0E02.toInt()
        c.drawCircle(x, y, r, paint)
        // Slot at 45°
        paint.strokeWidth = r * 0.26f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0xFF3A1202.toInt()
        val d = r * 0.6f
        c.drawLine(x - d, y + d, x + d, y - d, paint)
        paint.strokeCap = Paint.Cap.BUTT
    }

    private fun drawSwatch(c: Canvas, i: Int) {
        val (cx, cy, s) = cell(i)
        val colour = LcdColours.all[i].lcd
        val half = s / 2f
        if (i == chosen) {
            // Raised frame (the app's panel art) with a shadow
            val f = s * 0.24f
            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = 0x88000000.toInt()
            c.drawRoundRect(cx - half - f + f * 0.2f, cy - half - f + f * 0.4f, cx + half + f + f * 0.2f, cy + half + f + f * 0.4f, f, f, paint)
            raised.setBounds((cx - half - f).toInt(), (cy - half - f).toInt(), (cx + half + f).toInt(), (cy + half + f).toInt())
            raised.draw(c)
        }
        // Thin copper bezel
        val b = s * 0.06f
        rect.set(cx - half - b, cy - half - b, cx + half + b, cy + half + b)
        fill(copper(rect.top, rect.bottom))
        c.drawRoundRect(rect, s * 0.1f, s * 0.1f, paint)
        // Colour face: soft top highlight, slightly darker foot
        rect.set(cx - half, cy - half, cx + half, cy + half)
        fill(LinearGradient(
            0f, rect.top, 0f, rect.bottom,
            intArrayOf(
                LcdColours.mix(colour, 0xFFFFFFFF.toInt(), 0.18f),
                colour,
                LcdColours.mix(colour, 0xFF000000.toInt(), 0.14f),
            ),
            floatArrayOf(0f, 0.4f, 1f),
            Shader.TileMode.CLAMP,
        ))
        c.drawRoundRect(rect, s * 0.07f, s * 0.07f, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = context.dp(0.8f)
        paint.color = 0x66000000
        c.drawRoundRect(rect, s * 0.07f, s * 0.07f, paint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) {
            val hit = LcdColours.all.indices.firstOrNull { i ->
                val (cx, cy, s) = cell(i)
                val reach = s * 0.7f
                e.x in (cx - reach)..(cx + reach) && e.y in (cy - reach)..(cy + reach)
            }
            if (hit != null) {
                performClick()
                onPick(hit)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/** Settings pop-up (⋮ → Settings…): version, display colour, Privacy Policy and License note. */
fun MainActivity.showSettings() {
    val col = vbox()

    fun caption(s: String) = text(12f, Colors.COPPER, bold = true).apply {
        text = s
        letterSpacing = 0.03f
    }

    // Version
    val p = packageManager.getPackageInfo(packageName, 0)
    val build = if (android.os.Build.VERSION.SDK_INT >= 28) {
        p.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        p.versionCode.toLong()
    }
    // Version, with the maker's stamp on the right of the row
    val versionRow = hbox(Gravity.CENTER_VERTICAL)
    val versionText = vbox()
    versionText.addView(caption("Version"), lp(MATCH, WRAP))
    versionText.addView(
        text(14f, Colors.IVORY).apply { text = "${p.versionName} (build $build)" },
        lp(MATCH, WRAP).margins(this, 0f, 4f, 0f, 0f),
    )
    versionRow.addView(versionText, lp(0, WRAP, 1f))
    val stampBmp = Skin.bmp(this, R.drawable.stamp)
    val stampW = dpi(70f)
    versionRow.addView(
        android.widget.ImageView(this).apply {
            setImageBitmap(stampBmp)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            rotation = -6f
            contentDescription = "Maker's stamp"
        },
        lp(stampW, stampW * stampBmp.height / stampBmp.width).margins(this, 8f, 0f, 4f, 0f),
    )
    col.addView(versionRow, lp(MATCH, WRAP).margins(this, 0f, 0f, 0f, 14f))

    // Display colour: two copper-edged rails of swatches; the choice applies at once
    col.addView(caption("Display colour"), lp(MATCH, WRAP))
    val name = text(13f, Colors.IVORY).apply {
        gravity = Gravity.CENTER
    }
    lateinit var rails: ColourRails
    fun pick(i: Int) {
        rails.chosen = i
        name.text = LcdColours.all[i].name
        rails.contentDescription = "Display colour: ${LcdColours.all[i].name}"
    }
    rails = ColourRails(this) { i ->
        LcdColours.set(this, i)
        pick(i)
        recolour()
    }
    pick(LcdColours.index(this))
    col.addView(rails, lp(MATCH, WRAP).margins(this, 0f, 10f, 0f, 6f))
    col.addView(name, lp(MATCH, WRAP).margins(this, 0f, 0f, 0f, 14f))

    // Privacy Policy and License (as in SMSAnalyzer); not linked yet, a tap says so.
    col.addView(BevelRule(this), lp(MATCH, WRAP))
    val legal = hbox(Gravity.CENTER_VERTICAL)
    val docBmp = Skin.bmp(this, R.drawable.privacy_doc)
    val docW = dpi(64f)
    legal.addView(
        android.widget.ImageView(this).apply {
            setImageBitmap(docBmp)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = null
        },
        lp(docW, docW * docBmp.height / docBmp.width),
    )
    fun linkSpan(label: String): android.text.SpannableString {
        val s = android.text.SpannableString(label)
        s.setSpan(object : android.text.style.ClickableSpan() {
            override fun onClick(widget: View) {
                toast("$label will be available soon")
            }

            override fun updateDrawState(ds: android.text.TextPaint) {
                ds.color = Colors.COPPER
                ds.isFakeBoldText = true
                ds.isUnderlineText = true
            }
        }, 0, label.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return s
    }
    val legalText = text(12f, Colors.IVORY).apply {
        text = android.text.SpannableStringBuilder()
            .append("By using this app, you agree to our ")
            .append(linkSpan("Privacy Policy"))
            .append(" and ")
            .append(linkSpan("License"))
            .append(".")
        isSingleLine = false
        maxLines = 4
        ellipsize = null
        setLineSpacing(0f, 1.3f)
        movementMethod = android.text.method.LinkMovementMethod.getInstance()
        highlightColor = 0
    }
    legal.addView(legalText, lp(0, WRAP, 1f).margins(this, 12f, 0f, 0f, 0f))
    col.addView(legal, lp(MATCH, WRAP).margins(this, 0f, 12f, 0f, 4f))

    // Closed by the × in the title row (or a tap outside); no button row.
    woodDialog("Settings", col, positive = null, negative = null, closeX = true) { true }
}
