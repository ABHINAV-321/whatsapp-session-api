package `in`.zenvx.wasession

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * bdap-style design system, pure Views (no Compose — deliberate deviation for
 * CI reliability; see NOTES.md).
 *
 * Palette: cream background, deep indigo ink/primary, coral accent, white
 * cards with a warm border, 24dp card radius, pill buttons whose primary
 * variant sits on a coral "bottom edge".
 *
 * Typography: DM Sans is the brand font but we do not fetch or bundle binary
 * fonts in this part. We use the platform sans (sans-serif-medium for
 * headings, sans-serif for body), which is metrically close. To bundle DM
 * Sans later: drop dm_sans.ttf into res/font/, add res/font/dm_sans.xml, and
 * swap [Ui.headingTypeface]/[Ui.bodyTypeface] to
 * ResourcesCompat.getFont(context, R.font.dm_sans).
 */
fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

object Ui {
    val CREAM: Int = Color.parseColor("#FFF8EC")
    val INDIGO: Int = Color.parseColor("#2A1F4E")
    val CORAL: Int = Color.parseColor("#FF4F7B")
    val WHITE: Int = Color.WHITE
    val CARD_BORDER: Int = Color.parseColor("#EFE6D8")
    val TRACK_BEIGE: Int = Color.parseColor("#F3E9D7")
    val MUTED: Int = Color.parseColor("#7A718C")
    val SUCCESS: Int = Color.parseColor("#1E9E6A")
    val WARNING: Int = Color.parseColor("#E08A00")
    val DANGER: Int = Color.parseColor("#D93636")

    val headingTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val bodyTypeface: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val monoTypeface: Typeface = Typeface.create("monospace", Typeface.NORMAL)

    fun rounded(fill: Int, radiusDp: Int, ctx: Context, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.dp(radiusDp).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(ctx.dp(1), stroke)
        }

    /** White card: radius 24, warm border, comfortable padding. */
    fun card(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(WHITE, 24, ctx, CARD_BORDER)
        setPadding(ctx.dp(20), ctx.dp(20), ctx.dp(20), ctx.dp(20))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 0, ctx.dp(16)) }
    }

    /** Coral hero card (Home status). */
    fun heroCard(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(CORAL, 24, ctx)
        setPadding(ctx.dp(22), ctx.dp(22), ctx.dp(22), ctx.dp(22))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, 0, ctx.dp(16)) }
    }

    fun title(ctx: Context, text: String, sizeSp: Float = 22f, color: Int = INDIGO): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            typeface = headingTypeface
        }

    fun body(ctx: Context, text: String, sizeSp: Float = 14f, color: Int = INDIGO): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            typeface = bodyTypeface
            setLineSpacing(0f, 1.25f)
        }

    fun label(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text.uppercase()
        textSize = 11f
        setTextColor(MUTED)
        typeface = headingTypeface
        letterSpacing = 0.08f
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, ctx.dp(14), 0, ctx.dp(6)) }
    }

    /** Primary pill: indigo face on a coral bottom edge. */
    fun primaryButton(ctx: Context, text: String, onClick: () -> Unit): Button {
        val edge = rounded(CORAL, 999, ctx)
        val face = rounded(INDIGO, 999, ctx)
        val layers = LayerDrawable(arrayOf(edge, face)).apply {
            setLayerInset(1, 0, 0, 0, ctx.dp(4))
        }
        return Button(ctx).apply {
            this.text = text
            isAllCaps = false
            textSize = 15f
            setTextColor(WHITE)
            typeface = headingTypeface
            background = layers
            stateListAnimator = null
            setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, ctx.dp(10), 0, 0) }
            setOnClickListener { onClick() }
        }
    }

    /** Secondary pill: white face, warm border, indigo text. */
    fun secondaryButton(ctx: Context, text: String, onClick: () -> Unit): Button =
        Button(ctx).apply {
            this.text = text
            isAllCaps = false
            textSize = 15f
            setTextColor(INDIGO)
            typeface = headingTypeface
            background = rounded(WHITE, 999, ctx, CARD_BORDER)
            stateListAnimator = null
            setPadding(ctx.dp(20), ctx.dp(13), ctx.dp(20), ctx.dp(13))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, ctx.dp(10), 0, 0) }
            setOnClickListener { onClick() }
        }

    /** Small pill used for row actions (Cancel / Retry). */
    fun smallButton(ctx: Context, text: String, color: Int, onClick: () -> Unit): Button =
        Button(ctx).apply {
            this.text = text
            isAllCaps = false
            textSize = 13f
            setTextColor(color)
            typeface = headingTypeface
            background = rounded(WHITE, 999, ctx, CARD_BORDER)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, ctx.dp(8), ctx.dp(8), 0) }
            setOnClickListener { onClick() }
        }

    fun input(
        ctx: Context,
        hint: String,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        singleLine: Boolean = true
    ): EditText = EditText(ctx).apply {
        this.hint = hint
        this.inputType = inputType
        isSingleLine = singleLine
        textSize = 15f
        setTextColor(INDIGO)
        setHintTextColor(MUTED)
        typeface = bodyTypeface
        background = rounded(WHITE, 16, ctx, CARD_BORDER)
        setPadding(ctx.dp(16), ctx.dp(13), ctx.dp(16), ctx.dp(13))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    /** Status chip: tinted pill with colored text. */
    fun chip(ctx: Context, text: String, color: Int): TextView {
        val tint = Color.argb(28, Color.red(color), Color.green(color), Color.blue(color))
        return TextView(ctx).apply {
            this.text = text
            textSize = 11f
            setTextColor(color)
            typeface = headingTypeface
            gravity = Gravity.CENTER
            background = rounded(tint, 999, ctx)
            setPadding(ctx.dp(10), ctx.dp(4), ctx.dp(10), ctx.dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    fun spacer(ctx: Context, heightDp: Int): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, ctx.dp(heightDp))
    }
}
