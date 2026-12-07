package cc.linebreak.feature.transcript.user

import androidx.compose.runtime.Immutable
import java.time.Instant
import java.util.Locale
import kotlin.math.roundToInt
/**
 * A location shared from the composer's + menu: one fix and its nearest address. It travels as a
 * tagged block at the top of the prompt's text, and the transcript draws it as a card.
 */
@Immutable
data class SharedLocation(
    val latitude: Double,
    val longitude: Double,
    /** Horizontal accuracy in meters, when known. */
    val accuracy: Double? = null,
    /** The nearest place's name, when it isn't just the street address. */
    val place: String? = null,
    /** The nearest address, on one line. */
    val address: String? = null,
    val capturedAt: Instant = Instant.MIN,
) {
    val coordinateText: String get() = String.format(Locale.US, "%.6f, %.6f", latitude, longitude)

    val googleMapsURL: String
        get() = String.format(Locale.US, "https://www.google.com/maps/search/?api=1&query=%.6f,%.6f", latitude, longitude)

    val accuracyText: String? get() = accuracy?.let { "±${it.roundToInt()} m" }

    companion object {
        const val openTag = "<shared-location>"
        const val closeTag = "</shared-location>"

        /** A prompt that starts with a location block: the location, and the user's own text after it. */
        fun parse(text: String): Pair<SharedLocation, String>? {
            if (!text.startsWith(openTag)) return null
            val close = text.indexOf(closeTag)
            if (close < openTag.length) return null
            val body = text.substring(openTag.length, close)
            val fields = mutableMapOf<String, String>()
            for (line in body.split('\n')) {
                if (line.isEmpty()) continue
                val colon = line.indexOf(':')
                if (colon < 0) continue
                fields[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
            }
            val parts = (fields["Coordinates"] ?: "").split(',').filter { it.isNotEmpty() }.map { it.trim() }
            if (parts.size != 2) return null
            val latitude = parts[0].toDoubleOrNull() ?: return null
            val longitude = parts[1].toDoubleOrNull() ?: return null
            val accuracy = fields["Accuracy"]?.filter { it.isDigit() || it == '.' }?.toDoubleOrNull()
            val capturedAt = fields["Shared"]?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: Instant.MIN
            val location = SharedLocation(latitude, longitude, accuracy, fields["Place"], fields["Address"], capturedAt)
            val remainder = text.substring(close + closeTag.length).trim()
            return location to remainder
        }
    }
}
