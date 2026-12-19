package app.tempo.player.ui

import android.app.Activity
import app.tempo.player.data.Repo
import app.tempo.player.data.XtreamApi
import app.tempo.player.repo

/** The wording and the option lists for settings that appear in more than one place. */
object Choices {
    /** Name, then the two-letter code the player understands. */
    val LANGUAGES = listOf(
        "Albanian" to "sq", "Arabic" to "ar", "Bulgarian" to "bg", "Chinese" to "zh", "Croatian" to "hr",
        "Czech" to "cs", "Danish" to "da", "Dutch" to "nl", "English" to "en", "Finnish" to "fi",
        "French" to "fr", "German" to "de", "Greek" to "el", "Hebrew" to "he", "Hindi" to "hi",
        "Hungarian" to "hu", "Italian" to "it", "Japanese" to "ja", "Korean" to "ko", "Norwegian" to "no",
        "Persian" to "fa", "Polish" to "pl", "Portuguese" to "pt", "Romanian" to "ro", "Russian" to "ru",
        "Serbian" to "sr", "Spanish" to "es", "Swedish" to "sv", "Turkish" to "tr", "Ukrainian" to "uk",
        "Urdu" to "ur",
    )

    fun language(code: String, none: String): String = LANGUAGES.firstOrNull { it.second == code }?.first ?: none

    val REFRESH_HOURS = listOf(6 to "6 hours", 12 to "12 hours", 24 to "1 day", 72 to "3 days", 168 to "1 week")

    val CACHE_DAYS = listOf(0 to "Never", 1 to "Every day", 3 to "Every 3 days", 7 to "Every week", 30 to "Every month")

    fun cacheDays(days: Int): String = CACHE_DAYS.firstOrNull { it.first == days }?.second ?: "Every $days days"

    // The picture store never grows past 150 MB whatever is chosen, so larger limits would do nothing.
    val CACHE_MB = listOf(0 to "No limit", 25 to "25 MB", 50 to "50 MB", 100 to "100 MB")

    fun cacheLimit(mb: Int): String = CACHE_MB.firstOrNull { it.first == mb }?.second ?: "$mb MB"

    fun refresh(hours: Int): String = REFRESH_HOURS.firstOrNull { it.first == hours }?.second ?: "$hours hours"

    fun buffer(value: Int): String = when (value) {
        Repo.BUFFER_SMALL -> "Small"
        Repo.BUFFER_LARGE -> "Large"
        else -> "Normal"
    }

    fun picture(value: Int): String = when (value) {
        Repo.PICTURE_STRETCH -> "Stretch"
        Repo.PICTURE_ZOOM -> "Zoom"
        else -> "Fit"
    }

    /** Player names that providers commonly accept. */
    val USER_AGENTS = listOf(
        "Standard" to XtreamApi.DEFAULT_USER_AGENT,
        "Tempo Player" to "TempoPlayer",
        "VLC" to "VLC/3.0.21 LibVLC/3.0.21",
    )

    fun userAgent(value: String): String = USER_AGENTS.firstOrNull { it.second == value }?.first ?: "Custom"

    /** The picture-size menu, shared by Settings and the player. [onPicked] runs after the choice is saved. */
    fun choosePicture(activity: Activity, onPicked: () -> Unit) {
        val repo = activity.repo
        val now = repo.picture
        fun pick(value: Int, label: String) = Option(label, checked = value == now) { repo.picture = value; onPicked() }
        activity.panel("Picture size", listOf(
            pick(Repo.PICTURE_FIT, "Fit"),
            pick(Repo.PICTURE_STRETCH, "Stretch"),
            pick(Repo.PICTURE_ZOOM, "Zoom"),
        ), "Fit shows the whole picture, with black bars when its shape differs from the screen. Stretch fills the screen and can distort. Zoom fills the screen and cuts off the edges.")
    }
}
