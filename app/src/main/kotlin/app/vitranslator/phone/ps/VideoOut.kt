package app.vitranslator.phone.ps

import android.view.Surface

/**
 * Where the stream's video is shown, as it plays: the screen's picture (the Play tab's preview, or
 * the picture full screen) gives its surface here, and the stream's GPU ([GlFrames]) draws every
 * decoded frame into it, as Remote Play itself does. The reading's copies (a few a second) then no
 * longer make the picture on screen.
 */
object VideoOut {
    /** the surface to draw into, while one is on screen */
    @Volatile
    var surface: Surface? = null
        private set

    /** a stream is drawing into [surface] now (the reading's pictures aren't needed on screen) */
    @Volatile
    var drawing = false
        internal set

    /** Set by the stream while it draws: lets [surface] go (on its GL thread) before [clear] returns. */
    @Volatile
    internal var release: ((Surface) -> Unit)? = null

    /** The screen's picture shows this surface now (the last one set wins: the full screen over the preview). */
    fun set(s: Surface) {
        surface = s
    }

    /** That surface is going away: nothing draws into it once this returns. */
    fun clear(s: Surface) {
        if (surface === s) {
            surface = null
            drawing = false
        }
        release?.invoke(s)
    }
}
