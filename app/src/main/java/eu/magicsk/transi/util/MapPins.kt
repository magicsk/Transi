package eu.magicsk.transi.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.TypedValue
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.createBitmap
import eu.magicsk.transi.R
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The map's stop pins and stop groups, drawn like iOS's marker balloons: a round head with a short tail, in the stop
 * type's color from the stop search (bus red, regional bus yellow, train blue) with its icon, a light-to-dark gradient, a
 * thin edge and a soft shadow. A group is the same circle without the tail, as it stands for no one spot; iOS draws its
 * groups to the same measurements.
 */
object MapPins {
    /** How much larger the open stop's pin is, as iOS grows a selected marker. */
    const val SELECTED_SCALE = 1.35f

    /** Below a pin's tip, room for its shadow; the map shifts the pin down by this much, so the tip marks the stop. */
    const val TIP_PADDING_DP = 4f

    private const val HEAD_DP = 32f
    private const val TAIL_DP = 7f
    private const val SIDE_PADDING_DP = 4f
    private const val GLYPH_DP = 17f
    private const val GROUP_MIN_DP = 34f
    private const val GROUP_TEXT_PADDING_DP = 18f
    private const val GROUP_PADDING_DP = 5f
    private const val GROUP_TEXT_SP = 15f

    // About where the tail meets the head, either side of its bottom.
    private const val TAIL_JOIN_DEGREES = 17f
    private const val EDGE = 0x30000000
    private const val SHADOW = 0x61000000
    private const val GROUND_SHADOW = 0x55000000
    private const val DARK_GLYPH = 0xCC000000.toInt()

    /** The kinds of stop with a pin of their own; any other stop gets the gray one. */
    val KINDS = listOf("bus", "regio_bus", "train", "other")

    fun kind(type: String?) = type?.takeIf { it in KINDS } ?: "other"

    /** The pin's head and tail in px, without the shadow's room: what the stop's touch area and the picker's bubble use. */
    fun width(context: Context) = context.dp(HEAD_DP).roundToInt()
    fun height(context: Context) = context.dp(HEAD_DP + TAIL_DP).roundToInt()

    fun pin(context: Context, kind: String): Bitmap {
        val (icon, colorRes) = stopTypeIcon(kind.takeIf { it != "other" })
        val color = ContextCompat.getColor(context, colorRes)
        val radius = context.dp(HEAD_DP) / 2
        val side = context.dp(SIDE_PADDING_DP)
        val cx = side + radius
        val cy = side + radius
        val tipY = cy + radius + context.dp(TAIL_DP)
        val join = Math.toRadians(TAIL_JOIN_DEGREES.toDouble())
        val joinX = radius * Math.sin(join).toFloat()
        val joinY = cy + radius * Math.cos(join).toFloat()
        val bend = context.dp(1.9f)
        val bendY = cy + radius + context.dp(2.8f)
        val head = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
        val shape = Path().apply {
            moveTo(cx, tipY)
            quadTo(cx + bend, bendY, cx + joinX, joinY)
            // Counterclockwise over the top, from right of the tail to left of it.
            arcTo(head, 90f - TAIL_JOIN_DEGREES, -(360f - 2 * TAIL_JOIN_DEGREES))
            quadTo(cx - bend, bendY, cx, tipY)
            close()
        }
        val width = (2 * (side + radius)).toInt()
        val height = (tipY + context.dp(TIP_PADDING_DP)).toInt()
        return createBitmap(width, height).applyCanvas {
            // A blurred spot where the tip meets the map.
            val ground = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = GROUND_SHADOW
                maskFilter = BlurMaskFilter(context.dp(1.5f), BlurMaskFilter.Blur.NORMAL)
            }
            drawOval(cx - context.dp(5f), tipY - context.dp(1.6f), cx + context.dp(5f), tipY + context.dp(1.6f), ground)
            drawPath(shape, fill(context, color, cy - radius, tipY))
            drawPath(shape, edge(context))
            val glyph = AppCompatResources.getDrawable(context, icon)!!.mutate()
            glyph.setTint(if (kind == "regio_bus") DARK_GLYPH else Color.WHITE)
            val half = (context.dp(GLYPH_DP) / 2).toInt()
            glyph.setBounds(cx.toInt() - half, cy.toInt() - half, cx.toInt() + half, cy.toInt() + half)
            glyph.draw(this)
        }
    }

    /** A group of stops: [label] in the stop red's circle, centered on the group. */
    fun group(context: Context, label: String): Bitmap {
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, GROUP_TEXT_SP, context.resources.displayMetrics)
            typeface = Typeface.DEFAULT_BOLD
        }
        val diameter = max(context.dp(GROUP_MIN_DP), text.measureText(label) + context.dp(GROUP_TEXT_PADDING_DP))
        val padding = context.dp(GROUP_PADDING_DP)
        val size = (diameter + 2 * padding).toInt()
        val center = size / 2f
        val radius = diameter / 2
        val color = ContextCompat.getColor(context, R.color.table_red)
        return createBitmap(size, size).applyCanvas {
            drawCircle(center, center, radius, fill(context, color, center - radius, center + radius))
            drawCircle(center, center, radius, edge(context))
            val metrics = text.fontMetrics
            drawText(label, center, center - (metrics.ascent + metrics.descent) / 2, text)
        }
    }

    private fun fill(context: Context, color: Int, top: Float, bottom: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, top, 0f, bottom,
            ColorUtils.blendARGB(color, Color.WHITE, 0.22f), ColorUtils.blendARGB(color, Color.BLACK, 0.12f),
            Shader.TileMode.CLAMP,
        )
        setShadowLayer(context.dp(3f), 0f, context.dp(1.5f), SHADOW)
    }

    private fun edge(context: Context) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(0.75f)
        color = EDGE
    }

    private fun Context.dp(value: Float) = value * resources.displayMetrics.density
}
