package com.iltatrainer.app.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Small hand-drawn vector icons for the cards UI.
 *
 * Material's `material-icons-core` artifact (the only icon dependency in the build) does not
 * contain a microphone, and adding `material-icons-extended` for one glyph would add several
 * megabytes to the APK (R8 is disabled). These paths are the standard Material shapes drawn
 * directly, so the UI stays flat and native-looking instead of using a colour emoji.
 */
object VoiceIcons {

    /** Material "mic": capsule, pickup arc and stand. */
    val Mic: ImageVector by lazy {
        ImageVector.Builder(
            name = "VoiceMic",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            path(fill = SolidColor(Color.Black)) {
                // Capsule body.
                moveTo(12f, 14f)
                curveTo(13.66f, 14f, 14.99f, 12.66f, 14.99f, 11f)
                lineTo(15f, 5f)
                curveTo(15f, 3.34f, 13.66f, 2f, 12f, 2f)
                curveTo(10.34f, 2f, 9f, 3.34f, 9f, 5f)
                verticalLineTo(11f)
                curveTo(9f, 12.66f, 10.34f, 14f, 12f, 14f)
                close()
                // Pickup arc and stand.
                moveTo(17.3f, 11f)
                curveTo(17.3f, 14f, 14.76f, 16.1f, 12f, 16.1f)
                curveTo(9.24f, 16.1f, 6.7f, 14f, 6.7f, 11f)
                horizontalLineTo(5f)
                curveTo(5f, 14.41f, 7.72f, 17.23f, 11f, 17.72f)
                verticalLineTo(21f)
                horizontalLineTo(13f)
                verticalLineTo(17.72f)
                curveTo(16.28f, 17.23f, 19f, 14.41f, 19f, 11f)
                horizontalLineTo(17.3f)
                close()
            }
        }.build()
    }
}
