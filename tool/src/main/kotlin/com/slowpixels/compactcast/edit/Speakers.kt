package com.slowpixels.compactcast.edit

import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.model.Library
import com.slowpixels.compactcast.model.Speaker

/**
 * Speaker names in a transcript. On the Light Phone the AI is never asked who speaks (David, Dec 8: the audio-based
 * naming sent whole episodes to Gemini, on mobile data too, and one failed piece wasted the day's free requests).
 * Names come only from a show's own transcript ("Name: …" lines), and the listener can rename one by holding it.
 */
object Speakers {
    /** The listener's own name for a speaker, in this episode. */
    fun rename(episodeId: String, speakerId: Int, name: String) = renameIn(Cast.lib, episodeId, speakerId, name)

    internal fun renameIn(lib: Library, episodeId: String, speakerId: Int, name: String) {
        fun named(s: List<Speaker>) = s.map { if (it.id == speakerId) it.copy(name = name.trim().take(60)) else it }
        val a = lib.analysis(episodeId)
        if (a != null && a.transcript.isNotEmpty()) return lib.saveAnalysis(a.copy(speakers = named(a.speakers)))
        // The show's own transcript, on screen until (or instead of) an edit's.
        val p = lib.published(episodeId) ?: return
        lib.savePublished(episodeId, p.copy(speakers = named(p.speakers)))
    }
}
