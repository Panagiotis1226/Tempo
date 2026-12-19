package app.tempo.player.ui

/**
 * Notices a picture that has stopped while the sound carries on.
 *
 * It is shown the playback clock and the number of pictures drawn so far, every couple of seconds
 * while something is playing. A freeze is the clock moving on, several checks in a row, with no new
 * picture, on a stream that either was moving before or has never shown a picture at all. A radio
 * channel with a still image does neither, so it is left alone.
 */
class FreezeWatch(private val checksNeeded: Int = 3) {
    private var lastPosition = -1L
    private var lastFrames = -1
    private var moving = false
    private var stuck = 0

    /** Forget everything: playback was paused, stopped, or started again. */
    fun reset() {
        lastPosition = -1
        lastFrames = -1
        moving = false
        stuck = 0
    }

    /** True once, when the picture has been still for [checksNeeded] checks while the clock ran. */
    fun check(positionMs: Long, frames: Int): Boolean {
        val known = lastPosition >= 0 && frames >= lastFrames   // a lower count is a new decoder starting from zero
        val ran = known && positionMs - lastPosition >= 1_000
        val drawn = if (known) frames - lastFrames else 0
        if (drawn >= MOVING) moving = true
        stuck = if (ran && drawn == 0 && (moving || frames == 0)) stuck + 1 else 0
        lastPosition = positionMs
        lastFrames = frames
        if (stuck < checksNeeded) return false
        stuck = 0
        return true
    }

    private companion object {
        const val MOVING = 10   // pictures in one interval that make it a moving picture, not a slide show
    }
}
