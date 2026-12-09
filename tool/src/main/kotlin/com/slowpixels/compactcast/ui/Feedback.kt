package com.slowpixels.compactcast.ui

import com.slowpixels.compactcast.P
import com.slowpixels.compactcast.S
import com.slowpixels.compactcast.Words
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * A short line after a tap ("Marked played", "Skipped sponsor", "Deleted" with Undo), as the Kompakt's banner: it sits
 * just above the foot of the screen for a few seconds ([Band] in Page.kt), with at most one word to tap on its right.
 * Undo offers wait their turn, and their time starts only once they show (the Kompakt's [FeedbackQueue]).
 */
object Feedback {
    internal val state = MutableStateFlow<FeedbackQueue.Entry?>(null)
    private val queue = FeedbackQueue()
    private val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)
    private var clear: Job? = null
    private var timedId: Long? = null

    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** On the main thread, where the queue lives: background work (a refresh) calls it from its own. */
    private fun onMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block() else main.post(block)
    }

    fun show(text: String, seconds: Long = 4, actionLabel: String? = null,
             onExpire: (() -> Unit)? = null, onAction: (() -> Unit)? = null) = onMain {
        // A callback that throws is noted, not allowed to take the tool or the banners with it.
        fun guarded(f: (() -> Unit)?) = f?.let { { runCatching(it).onFailure { e -> com.slowpixels.compactcast.model.Problems.note("Banner action", e) }; Unit } }
        queue.show(text, seconds, actionLabel, guarded(onAction), guarded(onExpire))
        publish()
    }

    private fun publish() {
        val active = queue.active
        state.value = active
        // An unrelated notice must neither replace Undo nor restart its clock.
        if (timedId == active?.id) return
        clear?.cancel()
        timedId = active?.id
        clear = active?.let { entry -> scope.launch {
            delay(entry.seconds * 1000)
            queue.expire(entry.id)
            publish()
        } }
    }
    fun dismiss() = onMain { queue.dismissNotice(); publish() }
    fun runAction() = onMain { queue.runAction(); publish() }
    fun finishActions() = onMain { queue.finishActions(); publish() }
}

/** The Kompakt's banner has no full stop after a single short sentence; nor has this one. */
internal fun bannerText(text: String) = if (text.endsWith(".") && ". " !in text) text.dropLast(1) else text

internal fun deletedText(n: Int) = Words.many(P.home_episodes_deleted, n, Words.number(n))

internal fun deleteQuestion(n: Int) = Words.many(P.home_delete_question, n, Words.number(n))

internal fun newEpisodesText(n: Int) = if (n == 0) Words.of(S.home_no_new_episodes) else Words.many(P.home_new_episodes, n, Words.number(n))

internal fun showsText(n: Int) = Words.many(P.home_shows, n, Words.number(n))

/** What a check for new episodes says: the count, or, when no show could be read, why not. */
internal fun checkedText(c: com.slowpixels.compactcast.model.Library.Checked, online: Boolean) = when {
    !c.noneRead -> newEpisodesText(c.fresh)
    online -> Words.of(S.home_check_failed)
    else -> Words.of(S.home_no_connection)
}

fun ordinal(n: Int) = Words.of(when {
    n % 100 in 11..13 -> S.home_ordinal_th
    n % 10 == 1 -> S.home_ordinal_st
    n % 10 == 2 -> S.home_ordinal_nd
    n % 10 == 3 -> S.home_ordinal_rd
    else -> S.home_ordinal_th
}, n)
