package app.adc.woodbeat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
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
    val all = listOf(
        LcdColour("LCD green", 0xFF3FE03F.toInt(), 0xFF9CFF7A.toInt(), 0xFF0E220E.toInt(), 0xFF2A4A22.toInt(), 0xFF1E4A12.toInt()),
        LcdColour("Amber glow", 0xFFFFB43A.toInt(), 0xFFFFD27E.toInt(), 0xFF241809.toInt(), 0xFF4A3518.toInt(), 0xFF5A3A12.toInt()),
        LcdColour("Copper", 0xFFF0965A.toInt(), 0xFFFFD9B0.toInt(), 0xFF25130A.toInt(), 0xFF4E2A18.toInt(), 0xFF6B3418.toInt()),
        LcdColour("Brass", 0xFFE2C04A.toInt(), 0xFFF2D67A.toInt(), 0xFF221D09.toInt(), 0xFF48401A.toInt(), 0xFF4A3E14.toInt()),
        LcdColour("Oxblood", 0xFFE8705E.toInt(), 0xFFF5C9A8.toInt(), 0xFF260C0B.toInt(), 0xFF4E1E1A.toInt(), 0xFF4A1414.toInt()),
        LcdColour("Ivory inlay", 0xFFE6DAC6.toInt(), 0xFFFFF8EF.toInt(), 0xFF201C18.toInt(), 0xFF48403A.toInt(), 0xFF3A3026.toInt()),
    )

    private const val KEY = "lcd_colour"

    fun index(ctx: Context) = Engine.prefs(ctx).getInt(KEY, 0).coerceIn(0, all.size - 1)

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

/** Round swatch: the playing-row bar colour with a dot of the lit colour; a copper ring when chosen. */
private class Swatch(ctx: Context, val colour: LcdColour) : View(ctx) {
    var chosen = false
        set(v) {
            field = v
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val s = context.dpi(36f)
        setMeasuredDimension(s, s)
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = width / 2f - context.dp(4f)
        paint.style = Paint.Style.FILL
        paint.color = colour.bar
        c.drawCircle(cx, cy, r, paint)
        paint.color = colour.lcd
        c.drawCircle(cx, cy, r * 0.32f, paint)
        paint.style = Paint.Style.STROKE
        if (chosen) {
            paint.strokeWidth = context.dp(2.5f)
            paint.color = Colors.COPPER
            c.drawCircle(cx, cy, width / 2f - context.dp(1.5f), paint)
        } else {
            paint.strokeWidth = context.dp(1f)
            paint.color = 0x66000000
            c.drawCircle(cx, cy, r, paint)
        }
    }
}

/** Settings pop-up (⋮ → Settings…): version, display colour, and placeholders for privacy and licences. */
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

    // Playing-row colour: a sleek row of swatches; the choice applies at once
    col.addView(caption("Display colour"), lp(MATCH, WRAP))
    val name = text(12f, Colors.IVORY_DIM).apply {
        gravity = Gravity.CENTER
    }
    val row = hbox(Gravity.CENTER)
    val swatches = LcdColours.all.map { Swatch(this, it) }
    fun pick(i: Int) {
        swatches.forEachIndexed { j, s ->
            s.chosen = j == i
        }
        name.text = LcdColours.all[i].name
    }
    swatches.forEachIndexed { i, s ->
        s.setOnClickListener {
            LcdColours.set(this, i)
            pick(i)
            recolour()
        }
        row.addView(s, lp(0, WRAP, 1f))
    }
    pick(LcdColours.index(this))
    col.addView(row, lp(MATCH, WRAP).margins(this, 0f, 8f, 0f, 2f))
    col.addView(name, lp(MATCH, WRAP).margins(this, 0f, 0f, 0f, 14f))

    // Later: privacy policy and licences
    for (s in listOf("Privacy", "Licences")) {
        col.addView(BevelRule(this), lp(MATCH, WRAP))
        val line = hbox(Gravity.CENTER_VERTICAL)
        line.addView(text(14f, Colors.IVORY).apply { text = s }, lp(0, WRAP, 1f))
        line.addView(text(12f, Colors.IVORY_DIM).apply { text = "Coming soon" }, lp(WRAP, WRAP))
        col.addView(line, lp(MATCH, WRAP).margins(this, 0f, 10f, 0f, 10f))
    }

    // Closed by the × in the title row (or a tap outside); no button row.
    woodDialog("Settings", col, positive = null, negative = null, closeX = true) { true }
}
