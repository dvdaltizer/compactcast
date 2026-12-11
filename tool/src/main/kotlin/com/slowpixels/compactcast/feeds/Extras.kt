package com.slowpixels.compactcast.feeds

import com.slowpixels.compactcast.Cast
import com.slowpixels.compactcast.model.Published
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * What a show publishes with an episode besides its sound: chapters (a file its feed names, else the ones inside the MP3
 * itself) and a transcript (named in its feed). Read when an episode is first played and again once it's downloaded, and
 * kept beside the library, so they're there with no connection.
 */
object Extras {
    /** When each was last looked for, so that one with nothing to find isn't looked for again at every Play. */
    private val asked = ConcurrentHashMap<String, Long>()
    private const val AGAIN_MS = 10 * 60_000L

    /**
     * Reads what isn't kept yet. A feed that names a transcript or a chapters file that couldn't be read (no signal, a
     * transcript put up some hours after its episode) is asked again a while later. True when something new came of it.
     */
    suspend fun read(id: String): Boolean = withContext(Dispatchers.IO) {
        val lib = Cast.lib
        val e = lib.episode(id) ?: return@withContext false
        val had = lib.published(id) ?: Published()
        val wantsChapters = had.chapters.isEmpty()
        val wantsTranscript = !had.hasTranscript && e.transcripts.isNotEmpty()
        if (!wantsChapters && !wantsTranscript) return@withContext false
        val file = lib.localFile(e)?.takeIf { it.exists() }
        val now = android.os.SystemClock.elapsedRealtime()
        // A download may hold chapters the stream didn't give, and the feed may name more than it did.
        val was = asked.put("$id ${file != null} ${e.chaptersUrl} ${e.transcripts.size}", now)
        if (was != null && now - was < AGAIN_MS) return@withContext false
        val chapters = if (!wantsChapters) had.chapters else
            e.chaptersUrl?.let { url -> runCatching { FeedChapters.fetch(url) }.getOrNull() }?.takeIf { it.isNotEmpty() }
                ?: file?.let { MP3Chapters.read(it) }
                ?: MP3Chapters.readRemote(e.audioUrl)
        val words = if (wantsTranscript) PublishedTranscript.fetch(e.transcripts) else had
        val found = words.copy(chapters = chapters)
        if (found == had) return@withContext false
        lib.savePublished(id, found)
        true
    }
}
