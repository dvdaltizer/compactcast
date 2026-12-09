package com.slowpixels.compactcast

import com.slowpixels.compactcast.edit.WorkService
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightContext
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.hours

/**
 * Light's background jobs. A Light tool can't run a service of its own, so the edit queue runs in the tool's process
 * ([WorkService.kick]) and a job keeps that process awake while it does: Android keeps the phone awake and the tool
 * alive while one of its jobs runs (Kid Timer's way). A job may run about ten minutes, so near eight it starts the other
 * one and lets go once that's running. A second job, every couple of hours, checks every show for new episodes, as the
 * Kompakt's RefreshWorker did, and picks up any retries that came due while the tool wasn't running.
 */
object Jobs {
    private const val A = "awake-a"
    private const val B = "awake-b"
    private const val REFRESH = "refresh"
    private const val TURN_MS = 8 * 60_000L

    /** One of the two keep-awake jobs is running. */
    @Volatile private var holding = false

    /** The edit queue has work: a job keeps the tool awake until it's done. */
    fun keepAwake() {
        if (holding) return
        val ctx = Cast.context ?: return
        holding = true
        if (!LightWork.enqueue(ctx, A)) holding = false
    }

    /** Every few hours (Settings › My Feed › Check for new episodes), with the tool closed too. */
    fun scheduleRefresh(ctx: SealedLightContext) {
        LightWork.enqueuePeriodic(ctx, REFRESH, Cast.settings.v.refreshHours.coerceAtLeast(1).hours)
    }

    internal suspend fun awake(ctx: SealedLightContext, next: String): LightJobResult {
        Cast.start(ctx)
        holding = true
        val began = System.currentTimeMillis()
        // Waiting for the queue to start counts as work: a kick may land just after this job does.
        delay(2_000)
        while (WorkService.busy.value) {
            if (System.currentTimeMillis() - began > TURN_MS) {
                // Hand over before Android ends this one: the next job overlaps it for a moment.
                LightWork.enqueue(ctx, next)
                delay(15_000)
                return LightJobResult.Success(outputFilePath = null, message = null)
            }
            delay(5_000)
        }
        holding = false
        return LightJobResult.Success(outputFilePath = null, message = null)
    }

    internal suspend fun refresh(ctx: SealedLightContext): LightJobResult {
        Cast.start(ctx)
        runCatching {
            Cast.lib.refreshAll()
            Cast.lib.cleanUp(keep = Cast.player.ui.value.episodeId)
        }.onFailure { com.slowpixels.compactcast.model.Problems.note("Refresh", it) }
        WorkService.kick()
        // Stays while the queue works, so what the refresh found is edited before Android lets the tool sleep.
        while (WorkService.busy.value) delay(5_000)
        return LightJobResult.Success(outputFilePath = null, message = null)
    }
}

@LightJob("awake-a")
val awakeA: LightJobHandler = { ctx, _ -> Jobs.awake(ctx, "awake-b") }

@LightJob("awake-b")
val awakeB: LightJobHandler = { ctx, _ -> Jobs.awake(ctx, "awake-a") }

@LightJob("refresh")
val refreshJob: LightJobHandler = { ctx, _ -> Jobs.refresh(ctx) }
