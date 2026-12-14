package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp

internal const val TrashIcon = 29
internal const val CounselingIcon = 30
internal const val LinkIcon = 31
internal const val UnlinkIcon = 32
internal const val LmsTodoIcon = 33
internal const val AttachmentArchiveIcon = 34
internal const val AttachmentImageIcon = 35
internal const val AttachmentTableIcon = 36
internal const val AttachmentSlidesIcon = 37
internal const val AttachmentAudioIcon = 38
internal const val AttachmentDownloadIcon = 39
internal const val AttachmentFolderIcon = 40
internal const val InboxAttachIcon = 41
internal const val InboxSendIcon = 42
internal const val InboxRecipientIcon = 43
internal const val RecentNotificationsIcon = 44
internal const val LmsInboxIcon = 45

/** Small code-native outline icons, shared by Android and iOS. */
@Composable fun PickIcon(kind: Int, modifier: Modifier = Modifier.size(24.dp)) {
    val color = LocalContentColor.current
    Canvas(modifier) {
        val scale = size.width / 24
        val line = 1.8f * scale
        fun point(x: Float, y: Float) = Offset(x * scale, y * scale)
        fun segment(x: Float, y: Float, xx: Float, yy: Float) = drawLine(color, point(x, y), point(xx, yy), line, StrokeCap.Round)
        when (kind) {
            0 -> {
                val p = Path().apply { moveTo(3 * scale, 10 * scale); lineTo(12 * scale, 3 * scale); lineTo(21 * scale, 10 * scale) }
                drawPath(p, color, style = Stroke(line, cap = StrokeCap.Round))
                segment(5f, 9f, 5f, 21f); segment(5f, 21f, 19f, 21f); segment(19f, 21f, 19f, 9f)
                segment(10f, 21f, 10f, 14f); segment(10f, 14f, 14f, 14f); segment(14f, 14f, 14f, 21f)
            }
            1 -> {
                drawRoundRect(color, point(4f, 3f), Size(16 * scale, 18 * scale), CornerRadius(2 * scale), style = Stroke(line))
                segment(8f, 8f, 16f, 8f); segment(8f, 12f, 16f, 12f); segment(8f, 16f, 13f, 16f)
            }
            2 -> {
                drawRoundRect(color, point(3f, 4f), Size(18 * scale, 14 * scale), CornerRadius(4 * scale), style = Stroke(line))
                segment(7f, 18f, 5f, 21f); segment(5f, 21f, 11f, 18f)
                listOf(8f, 12f, 16f).forEach { drawCircle(color, 1 * scale, point(it, 11f)) }
            }
            3 -> {
                drawRoundRect(color, point(3f, 5f), Size(18 * scale, 16 * scale), CornerRadius(2 * scale), style = Stroke(line))
                segment(3f, 10f, 21f, 10f); segment(8f, 3f, 8f, 7f); segment(16f, 3f, 16f, 7f)
                listOf(7f, 12f, 17f).forEach { drawCircle(color, 1 * scale, point(it, 15f)) }
            }
            5 -> { segment(4f, 6f, 20f, 6f); segment(4f, 12f, 20f, 12f); segment(4f, 18f, 20f, 18f) }
            6 -> { segment(6f, 6f, 18f, 18f); segment(6f, 18f, 18f, 6f) }
            7 -> {
                drawCircle(color, 9 * scale, point(12f, 12f), style = Stroke(line))
                segment(12f, 6f, 12f, 12f); segment(12f, 12f, 16f, 14f)
            }
            8 -> { segment(5f, 12f, 19f, 12f); segment(12f, 5f, 12f, 19f) }
            9 -> { segment(7f, 10f, 12f, 15f); segment(12f, 15f, 17f, 10f) }
            10 -> {
                val book = Path().apply {
                    moveTo(12 * scale, 5 * scale); lineTo(3 * scale, 3 * scale); lineTo(3 * scale, 19 * scale)
                    lineTo(12 * scale, 21 * scale); lineTo(21 * scale, 19 * scale); lineTo(21 * scale, 3 * scale)
                    close()
                }
                drawPath(book, color, style = Stroke(line, cap = StrokeCap.Round))
                segment(12f, 5f, 12f, 21f)
            }
            11 -> {
                val angles = floatArrayOf(-18f, -12f, 12f, 18f)
                val radii = floatArrayOf(8f, 10f, 10f, 8f)
                val gear = Path().apply {
                    repeat(8) { tooth ->
                        angles.forEachIndexed { index, angle ->
                            val radians = (tooth * 45f + angle) * kotlin.math.PI / 180
                            val x = 12f + radii[index] * kotlin.math.cos(radians).toFloat()
                            val y = 12f + radii[index] * kotlin.math.sin(radians).toFloat()
                            if (tooth == 0 && index == 0) moveTo(x * scale, y * scale)
                            else lineTo(x * scale, y * scale)
                        }
                    }
                    close()
                }
                drawPath(gear, color, style = Stroke(line, join = StrokeJoin.Round))
                drawCircle(color, 3.25f * scale, point(12f, 12f), style = Stroke(line))
            }
            12 -> {
                val cap = Path().apply {
                    moveTo(12 * scale, 5 * scale)
                    lineTo(22 * scale, 10 * scale)
                    lineTo(12 * scale, 15 * scale)
                    lineTo(2 * scale, 10 * scale)
                    close()
                }
                drawPath(cap, color, style = Stroke(line, cap = StrokeCap.Round))
                val under = Path().apply {
                    moveTo(6 * scale, 12.5f * scale)
                    lineTo(6 * scale, 17 * scale)
                    lineTo(12 * scale, 20 * scale)
                    lineTo(18 * scale, 17 * scale)
                    lineTo(18 * scale, 12.5f * scale)
                }
                drawPath(under, color, style = Stroke(line, cap = StrokeCap.Round))
                segment(21f, 10.5f, 21f, 18f)
            }
            13 -> {
                drawCircle(color, 5.5f * scale, point(10.5f, 10.5f), style = Stroke(line))
                segment(14.5f, 14.5f, 20f, 20f)
            }
            14 -> {
                segment(4f, 6f, 20f, 6f); segment(4f, 12f, 20f, 12f); segment(4f, 18f, 20f, 18f)
                listOf(Offset(9f, 6f), Offset(15f, 12f), Offset(10f, 18f)).forEach {
                    drawCircle(color, 2f * scale, point(it.x, it.y))
                }
            }
            15 -> {
                segment(3f, 6f, 15f, 6f); segment(3f, 12f, 12f, 12f); segment(3f, 18f, 9f, 18f)
                segment(19f, 5f, 19f, 20f); segment(16f, 17f, 19f, 20f); segment(19f, 20f, 22f, 17f)
            }
            16 -> {
                val play = Path().apply { moveTo(7 * scale, 4 * scale); lineTo(20 * scale, 12 * scale); lineTo(7 * scale, 20 * scale); close() }
                drawPath(play, color, style = Stroke(line, cap = StrokeCap.Round))
            }
            17 -> {
                val bell = Path().apply {
                    moveTo(4 * scale, 17 * scale)
                    quadraticTo(6 * scale, 15 * scale, 6 * scale, 10 * scale)
                    cubicTo(6 * scale, 2 * scale, 18 * scale, 2 * scale, 18 * scale, 10 * scale)
                    quadraticTo(18 * scale, 15 * scale, 20 * scale, 17 * scale)
                    close()
                }
                drawPath(bell, color, style = Stroke(line, cap = StrokeCap.Round))
                drawArc(color, 0f, 180f, false, point(9.5f, 18f), Size(5 * scale, 3 * scale),
                    style = Stroke(line, cap = StrokeCap.Round))
            }
            18 -> {
                drawArc(color, 199f, 150f, false, point(4f, 4f), Size(16 * scale, 16 * scale),
                    style = Stroke(line, cap = StrokeCap.Round))
                drawArc(color, 19f, 150f, false, point(4f, 4f), Size(16 * scale, 16 * scale),
                    style = Stroke(line, cap = StrokeCap.Round))
                segment(20f, 4f, 20f, 10.5f); segment(20f, 10.5f, 14f, 10.5f)
                segment(4f, 20f, 4f, 13.5f); segment(4f, 13.5f, 10f, 13.5f)
            }
            19 -> {
                segment(5f, 12f, 10f, 17f)
                segment(10f, 17f, 19f, 7f)
            }
            20 -> {
                val megaphone = Path().apply {
                    moveTo(3 * scale, 9 * scale)
                    lineTo(9 * scale, 9 * scale)
                    lineTo(18 * scale, 5 * scale)
                    lineTo(18 * scale, 17 * scale)
                    lineTo(9 * scale, 13 * scale)
                    lineTo(3 * scale, 13 * scale)
                    close()
                }
                drawPath(megaphone, color, style = Stroke(line))
                segment(6f, 13f, 8f, 19f); segment(8f, 19f, 11f, 19f)
                segment(11f, 19f, 9f, 13f); segment(21f, 11f, 23f, 11f)
            }
            21 -> {
                val door = Path().apply {
                    moveTo(14f * scale, 6f * scale)
                    lineTo(14f * scale, 4f * scale)
                    lineTo(4f * scale, 4f * scale)
                    lineTo(4f * scale, 20f * scale)
                    lineTo(14f * scale, 20f * scale)
                    lineTo(14f * scale, 18f * scale)
                }
                drawPath(door, color, style = Stroke(line, cap = StrokeCap.Round, join = StrokeJoin.Round))
                segment(9f, 12f, 21f, 12f)
                segment(17f, 8f, 21f, 12f)
                segment(21f, 12f, 17f, 16f)
            }
            22 -> {
                val tag = Path().apply {
                    moveTo(4f * scale, 4f * scale)
                    lineTo(12f * scale, 4f * scale)
                    lineTo(21f * scale, 13f * scale)
                    lineTo(13f * scale, 21f * scale)
                    lineTo(4f * scale, 12f * scale)
                    close()
                }
                drawPath(tag, color, style = Stroke(line, join = StrokeJoin.Round))
                drawCircle(color, 1.2f * scale, point(8.5f, 8.5f))
            }
            23 -> {
                listOf(4f, 13f).forEach { top ->
                    drawRoundRect(color, point(3f, top), Size(18 * scale, 7 * scale), CornerRadius(2 * scale), style = Stroke(line))
                    drawCircle(color, 1f * scale, point(7f, top + 3.5f))
                    segment(11f, top + 3.5f, 17f, top + 3.5f)
                }
            }
            24 -> {
                segment(20f, 12f, 4f, 12f)
                segment(4f, 12f, 11f, 5f)
                segment(4f, 12f, 11f, 19f)
            }
            25 -> {
                segment(4f, 4f, 4f, 20f)
                segment(4f, 20f, 21f, 20f)
                segment(9f, 15f, 9f, 12f)
                segment(14f, 15f, 14f, 9f)
                segment(19f, 15f, 19f, 5f)
            }
            26 -> {
                drawRoundRect(color, point(4f, 3f), Size(16 * scale, 18 * scale), CornerRadius(2 * scale), style = Stroke(line))
                for (y in listOf(9f, 15f)) {
                    segment(7f, y, 8.5f, y + 1.5f)
                    segment(8.5f, y + 1.5f, 11f, y - 1f)
                    segment(14f, y, 17f, y)
                }
            }
            27 -> {
                for (x in listOf(5f, 12f, 19f)) drawCircle(color, 1.6f * scale, point(x, 12f))
            }
            28 -> {
                val pencil = Path().apply {
                    moveTo(4f * scale, 20f * scale)
                    lineTo(5f * scale, 15.5f * scale)
                    lineTo(17.5f * scale, 3f * scale)
                    lineTo(21f * scale, 6.5f * scale)
                    lineTo(8.5f * scale, 19f * scale)
                    close()
                }
                drawPath(pencil, color, style = Stroke(line, join = StrokeJoin.Round))
                segment(15f, 5.5f, 18.5f, 9f)
            }
            TrashIcon -> {
                segment(4f, 6f, 20f, 6f)
                segment(9f, 6f, 9f, 3f); segment(9f, 3f, 15f, 3f); segment(15f, 3f, 15f, 6f)
                val bin = Path().apply {
                    moveTo(6f * scale, 6f * scale)
                    lineTo(7f * scale, 20f * scale)
                    lineTo(17f * scale, 20f * scale)
                    lineTo(18f * scale, 6f * scale)
                }
                drawPath(bin, color, style = Stroke(line, join = StrokeJoin.Round))
                segment(10f, 10f, 10f, 16f); segment(14f, 10f, 14f, 16f)
            }
            LinkIcon, UnlinkIcon -> rotate(-45f, point(12f, 12f)) {
                val stroke = Stroke(line)
                drawRoundRect(color, point(2f, 8.5f), Size(9 * scale, 7 * scale), CornerRadius(3.5f * scale), style = stroke)
                drawRoundRect(color, point(13f, 8.5f), Size(9 * scale, 7 * scale), CornerRadius(3.5f * scale), style = stroke)
                if (kind == LinkIcon) segment(8f, 12f, 16f, 12f)
                else {
                    segment(12f, 5.5f, 12f, 2.5f)
                    segment(12f, 18.5f, 12f, 21.5f)
                }
            }
            CounselingIcon -> {
                val stroke = Stroke(1.4f * scale, cap = StrokeCap.Round, join = StrokeJoin.Round)
                val bubble = Path().apply {
                    moveTo(7f * scale, 1.8f * scale)
                    lineTo(17f * scale, 1.8f * scale)
                    quadraticTo(18f * scale, 1.8f * scale, 18f * scale, 2.8f * scale)
                    lineTo(18f * scale, 6.9f * scale)
                    quadraticTo(18f * scale, 8f * scale, 17f * scale, 8f * scale)
                    lineTo(15.8f * scale, 8f * scale)
                    lineTo(14.4f * scale, 9.6f * scale)
                    lineTo(13f * scale, 8f * scale)
                    lineTo(11f * scale, 8f * scale)
                    lineTo(9.6f * scale, 9.6f * scale)
                    lineTo(8.2f * scale, 8f * scale)
                    lineTo(7f * scale, 8f * scale)
                    quadraticTo(6f * scale, 8f * scale, 6f * scale, 6.9f * scale)
                    lineTo(6f * scale, 2.8f * scale)
                    quadraticTo(6f * scale, 1.8f * scale, 7f * scale, 1.8f * scale)
                    close()
                }
                drawPath(bubble, color, style = stroke)
                for (x in listOf(9f, 12f, 15f)) drawCircle(color, 0.65f * scale, point(x, 4.9f))
                for (side in listOf(1, -1)) {
                    fun x(value: Float) = (if (side == 1) value else 24f - value) * scale
                    drawCircle(color, 2.25f * scale, Offset(x(5.1f), 12.35f * scale), style = stroke)
                    val person = Path().apply {
                        moveTo(x(3.1f), 16f * scale)
                        quadraticTo(x(1.8f), 16.6f * scale, x(1.8f), 18.1f * scale)
                        lineTo(x(1.8f), 20.3f * scale)
                        quadraticTo(x(1.8f), 21.3f * scale, x(2.8f), 21.3f * scale)
                        lineTo(x(6.6f), 21.3f * scale)
                        lineTo(x(7.2f), 22.4f * scale)
                        moveTo(x(6.6f), 16f * scale)
                        lineTo(x(8.4f), 18.2f * scale)
                        lineTo(x(10f), 18.2f * scale)
                    }
                    drawPath(person, color, style = stroke)
                }
                segment(8f, 18.2f, 16f, 18.2f)
                segment(12f, 18.5f, 12f, 22.1f)
            }
            AttachmentArchiveIcon -> {
                drawRoundRect(color, point(4f, 4f), Size(16 * scale, 16 * scale), CornerRadius(2 * scale), style = Stroke(line))
                segment(12f, 4f, 12f, 14f)
                segment(10f, 8f, 12f, 8f); segment(12f, 11f, 14f, 11f)
                drawCircle(color, 1.3f * scale, point(12f, 16f), style = Stroke(line))
            }
            AttachmentImageIcon -> {
                drawRoundRect(color, point(3f, 4f), Size(18 * scale, 16 * scale), CornerRadius(2 * scale), style = Stroke(line))
                drawCircle(color, 1.5f * scale, point(16f, 9f))
                segment(4f, 16f, 9f, 11f); segment(9f, 11f, 16f, 18f)
                segment(13f, 15f, 16f, 13f); segment(16f, 13f, 20f, 17f)
            }
            AttachmentTableIcon -> {
                drawRoundRect(color, point(4f, 4f), Size(16 * scale, 16 * scale), CornerRadius(2 * scale), style = Stroke(line))
                segment(4f, 9f, 20f, 9f); segment(4f, 14f, 20f, 14f); segment(11f, 9f, 11f, 20f)
            }
            AttachmentSlidesIcon -> {
                drawRoundRect(color, point(3f, 4f), Size(18 * scale, 13 * scale), CornerRadius(2 * scale), style = Stroke(line))
                segment(12f, 17f, 12f, 21f); segment(8f, 21f, 16f, 21f)
                segment(7f, 9f, 17f, 9f); segment(7f, 12f, 13f, 12f)
            }
            AttachmentAudioIcon -> {
                drawCircle(color, 2.4f * scale, point(8f, 17f), style = Stroke(line))
                segment(10.5f, 17f, 10.5f, 5f); segment(10.5f, 5f, 18f, 8f)
            }
            InboxAttachIcon -> {
                val clip = Path().apply {
                    moveTo(8f * scale, 13f * scale)
                    lineTo(14f * scale, 7f * scale)
                    quadraticTo(17f * scale, 4f * scale, 19f * scale, 7f * scale)
                    quadraticTo(21f * scale, 9f * scale, 18f * scale, 12f * scale)
                    lineTo(11f * scale, 19f * scale)
                    quadraticTo(7f * scale, 23f * scale, 4f * scale, 19f * scale)
                    quadraticTo(1f * scale, 16f * scale, 5f * scale, 12f * scale)
                    lineTo(13f * scale, 4f * scale)
                }
                drawPath(clip, color, style = Stroke(line, cap = StrokeCap.Round))
            }
            InboxSendIcon -> {
                segment(12f, 20f, 12f, 4f)
                segment(5.5f, 10.5f, 12f, 4f); segment(12f, 4f, 18.5f, 10.5f)
            }
            AttachmentFolderIcon -> {
                val folder = Path().apply {
                    moveTo(3f * scale, 19f * scale)
                    lineTo(3f * scale, 6f * scale)
                    lineTo(9f * scale, 6f * scale)
                    lineTo(11f * scale, 8f * scale)
                    lineTo(21f * scale, 8f * scale)
                    lineTo(21f * scale, 19f * scale)
                    close()
                }
                drawPath(folder, color, style = Stroke(line, join = StrokeJoin.Round))
            }
            AttachmentDownloadIcon -> {
                segment(12f, 3f, 12f, 14f)
                segment(7.5f, 10f, 12f, 14.5f); segment(12f, 14.5f, 16.5f, 10f)
                segment(4f, 15f, 4f, 20f); segment(4f, 20f, 20f, 20f); segment(20f, 20f, 20f, 15f)
            }
            LmsTodoIcon -> {
                val barStroke = 2.8f * scale
                val dotRadius = 1.45f * scale
                listOf(6.6f to 18.0f, 12.0f to 20.6f, 17.4f to 14.0f).forEach { (y, endX) ->
                    drawCircle(color, dotRadius, point(3.2f, y))
                    drawLine(color, point(8.0f, y), point(endX, y), barStroke, StrokeCap.Round)
                }
            }
            RecentNotificationsIcon -> {
                val bell = Path().apply {
                    moveTo(4f * scale, 17f * scale)
                    cubicTo(5.3f * scale, 15.9f * scale, 6.5f * scale, 14.5f * scale, 6.5f * scale, 12f * scale)
                    lineTo(6.5f * scale, 9f * scale)
                    cubicTo(6.5f * scale, 5.9f * scale, 8.9f * scale, 3.5f * scale, 12f * scale, 3.5f * scale)
                    cubicTo(15.1f * scale, 3.5f * scale, 17.5f * scale, 5.9f * scale, 17.5f * scale, 9f * scale)
                    lineTo(17.5f * scale, 12f * scale)
                    cubicTo(17.5f * scale, 14.5f * scale, 18.7f * scale, 15.9f * scale, 20f * scale, 17f * scale)
                    close()
                }
                drawPath(bell, color, style = Stroke(line, join = StrokeJoin.Round))
                drawArc(color, 0f, 180f, false, point(9.8f, 18.4f), Size(4.4f * scale, 4.4f * scale),
                    style = Stroke(line, cap = StrokeCap.Round))
            }
            LmsInboxIcon -> {
                drawRoundRect(color, point(3f, 5.5f), Size(18f * scale, 13f * scale),
                    CornerRadius(2.5f * scale), style = Stroke(line))
                segment(4f, 7f, 12f, 12.8f)
                segment(12f, 12.8f, 20f, 7f)
            }
            // InboxRecipientIcon and fallback outline person icon.
            else -> {
                drawCircle(color, 4 * scale, point(12f, 7f), style = Stroke(line))
                drawArc(color, 180f, 180f, false, point(4f, 14f), Size(16 * scale, 14 * scale), style = Stroke(line))
            }
        }
    }
}
