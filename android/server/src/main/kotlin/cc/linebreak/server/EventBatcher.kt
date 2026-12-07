package cc.linebreak.server

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DependencyKey
import cc.linebreak.core.log.AppLog
import cc.linebreak.server.model.utf8Length
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What [EventBatcher] calls as events pass through, installed by the features that own them
 * (`DependencyValues.installRoot { this[EventBatcherHooks] = … }`):
 *
 * - [prepareMarkdown] projects a text part's Markdown off the reducer's path. For a streaming part,
 *   [text] is the accumulated text so far and the transcript applies `holdingPendingMarker` itself;
 *   for an ended part it's the final text.
 * - [record] sees every event once per upstream connection.
 */
class EventBatcherHooks(
    val prepareMarkdown: (partID: String, text: String, isStreaming: Boolean) -> Unit = { _, _, _ -> },
    val record: (LiNEBREAKServerEvent) -> Unit = {},
) {
    companion object Key : DependencyKey<EventBatcherHooks> {
        override val liveValue: EventBatcherHooks = EventBatcherHooks()
        override val testValue: EventBatcherHooks = EventBatcherHooks()
    }
}

/** What happened to one event [EventBatcher] handed downstream. */
sealed interface EventEmission {
    /** Queued, with [remaining] free slots left in the buffer. */
    data class Enqueued(val remaining: Int) : EventEmission

    /** The buffer was full. The downstream has already ended with [EventStreamOverflow]. */
    data object Dropped : EventEmission

    /** The downstream is closed. */
    data object Terminated : EventEmission
}

/**
 * Keeps high-frequency events out of reducers: adjacent deltas for one part coalesce and flush
 * [flushInterval] after the first, at most 256 mutations per batch. A non-content event first
 * flushes the deltas it must follow. Under pressure, sessions off screen lose their streaming
 * deltas. Anything [emit] reports but [EventEmission.Enqueued] ends the batcher.
 */
class EventBatcher(
    private val scope: CoroutineScope,
    private val emit: (LiNEBREAKServerEvent) -> EventEmission,
    private val hooks: EventBatcherHooks = EventBatcherHooks(),
    private val clock: Clock,
    private val flushInterval: Duration = 75.milliseconds,
    private val capacity: Int = BUFFER_CAPACITY,
    private val isFocused: (String) -> Boolean = { true },
    private val onOverflow: (EventStreamOverflow) -> Unit = { throw it },
) {
    private val lock = Any()
    private data class Target(val sessionID: String, val harnessID: String?)
    private val pending = LinkedHashMap<Target, MutableList<LiNEBREAKLiveContentEvent>>()
    private var flushJob: Job? = null
    private var isTerminated = false

    /** This connection's accumulated text per part, as the reducer accumulates it. */
    private class PartText(val sessionID: String, val fromStart: Boolean) {
        val text = StringBuilder()
        var bytes = 0L
    }
    private data class PartKey(val target: Target, val partID: String)
    private val liveText = LinkedHashMap<PartKey, PartText>()
    /** A gap in delivery without a recoverable prefix: wait for the authoritative TextEnded. */
    private val discarded = mutableSetOf<PartKey>()

    /** The buffer's free slots after the last emission, and when that was measured. */
    private var remaining = capacity
    private var remainingMeasuredAt = clock.now()
    private var shedDeltas = 0
    private var shedBatches = 0

    /**
     * Half the buffer is waiting on a slow main thread. A reading older than a second is stale:
     * nothing was emitted since, so the reducer has caught up.
     */
    private val isUnderPressure: Boolean
        get() = remaining <= capacity / 2 && clock.now() - remainingMeasuredAt < 1.seconds

    /**
     * Attach a complete prefix whenever this connection has one: a screen can open between flush
     * and delivery. Under pressure, sessions off screen drop streaming deltas but keep their ends
     * and every other event.
     */
    private fun prepare(events: List<LiNEBREAKLiveContentEvent>, target: Target): List<LiNEBREAKLiveContentEvent> {
        val sessionID = target.sessionID
        val focused = isFocused(sessionID)
        val shed = !focused && isUnderPressure
        val kept = ArrayList<LiNEBREAKLiveContentEvent>(events.size)
        for (event in events) {
            val prepared = when (event) {
                is LiNEBREAKLiveContentEvent.TextStarted -> {
                    val id = PartKey(target, "${event.messageID}-text-${event.ordinal}")
                    if (id !in discarded) liveText.getOrPut(id) { PartText(sessionID, fromStart = true) }
                    event
                }
                is LiNEBREAKLiveContentEvent.ReasoningStarted -> {
                    val id = PartKey(target, "${event.messageID}-reasoning-${event.ordinal}")
                    if (id !in discarded) liveText.getOrPut(id) { PartText(sessionID, fromStart = true) }
                    event
                }
                is LiNEBREAKLiveContentEvent.TextDelta -> {
                    val id = PartKey(target, "${event.messageID}-text-${event.ordinal}")
                    val part = accumulate(id, event.delta, sessionID, focused, shed) ?: continue
                    if (!part.fromStart && !focused) event else {
                        val text = part.text.toString()
                        if (focused) hooks.prepareMarkdown(id.partID, text, true)
                        if (part.fromStart) event.copy(accumulatedText = text) else event
                    }
                }
                is LiNEBREAKLiveContentEvent.TextEnded -> {
                    val id = PartKey(target, "${event.messageID}-text-${event.ordinal}")
                    liveText.remove(id)
                    discarded.remove(id)
                    if (focused) hooks.prepareMarkdown(id.partID, event.text, false)
                    event
                }
                is LiNEBREAKLiveContentEvent.ReasoningDelta -> {
                    val delta = event.delta
                    if (delta == null) {
                        if (shed) continue else event
                    } else {
                        val id = PartKey(target, "${event.messageID}-reasoning-${event.ordinal}")
                        val part = accumulate(id, delta, sessionID, focused, shed) ?: continue
                        if (part.fromStart) event.copy(accumulatedText = part.text.toString()) else event
                    }
                }
                is LiNEBREAKLiveContentEvent.ReasoningEnded -> {
                    val id = PartKey(target, "${event.messageID}-reasoning-${event.ordinal}")
                    liveText.remove(id)
                    discarded.remove(id)
                    event
                }
                is LiNEBREAKLiveContentEvent.ToolInputDelta -> if (shed) continue else event
                else -> event
            }
            kept += prepared
        }
        if (liveText.size > OFFSCREEN_PART_LIMIT) {
            // LinkedHashMap preserves start order. Only offscreen accumulators share this budget.
            val offscreen = liveText.mapNotNull { (id, part) -> id.takeUnless { isFocused(part.sessionID) } }
            for (i in 0 until offscreen.size - OFFSCREEN_PART_LIMIT) discard(offscreen[i])
        }
        if (shed) {
            shedDeltas += events.size - kept.size
            if (kept.isEmpty()) shedBatches += 1
        }
        return kept
    }

    /** Adds [delta] to part [id]'s text on this connection. Null when the delta is dropped. */
    private fun accumulate(id: PartKey, delta: String, sessionID: String, focused: Boolean, shed: Boolean): PartText? {
        if (id in discarded) return null
        val part = liveText.getOrPut(id) { PartText(sessionID, fromStart = false) }
        part.bytes += utf8Length(delta)
        if ((shed && !part.fromStart) || (!focused && part.bytes > OFFSCREEN_PART_BYTE_LIMIT)) {
            discard(id)
            return null
        }
        part.text.append(delta)
        return if (shed) null else part
    }

    private fun discard(id: PartKey) {
        liveText.remove(id)
        discarded.add(id)
    }

    fun receive(event: LiNEBREAKServerEvent) {
        synchronized(lock) {
            if (isTerminated) return
            hooks.record(event)
            if (event !is LiNEBREAKServerEvent.ContentBatch) {
                val target = event.targetSessionID
                if (target != null) flush(Target(target, event.harnessID)) else flushLocked()
                emitLocked(event)
                return
            }
            val target = Target(event.sessionID, event.harnessID)
            pending.getOrPut(target) { mutableListOf() }.appendCoalescingDeltas(event.events)
            if ((pending[target]?.size ?: 0) >= BATCH_LIMIT) {
                flush(target)
                return
            }
            if (pending.values.sumOf { it.size } >= BATCH_LIMIT) {
                flushLocked()
                return
            }
            if (flushJob != null) return
            flushJob = scope.launch {
                clock.sleep(flushInterval)
                if (!isActive) return@launch
                flush()
            }
        }
    }

    private fun flush(target: Target) {
        val events = pending.remove(target)
        if (events.isNullOrEmpty()) return
        if (pending.isEmpty()) {
            flushJob?.cancel()
            flushJob = null
        }
        emitBatch(target, events)
    }

    /** Delivers every pending batch now. */
    fun flush() = synchronized(lock) { flushLocked() }

    private fun flushLocked() {
        flushJob?.cancel()
        flushJob = null
        if (pending.isEmpty()) return
        val batches = pending.toList()
        pending.clear()
        for ((target, events) in batches) {
            if (events.isEmpty()) continue
            if (isTerminated) return
            emitBatch(target, events)
        }
    }

    private fun emitBatch(target: Target, events: List<LiNEBREAKLiveContentEvent>) {
        val kept = prepare(events, target)
        if (liveText.size + discarded.size > UNFINISHED_PART_LIMIT) {
            AppLog.stream.notice { "Event buffer overflow: too many unfinished text parts" }
            terminate()
            onOverflow(EventStreamOverflow())
            return
        }
        if (kept.isEmpty()) return
        emitLocked(LiNEBREAKServerEvent.ContentBatch(target.sessionID, kept, target.harnessID))
    }

    private fun emitLocked(event: LiNEBREAKServerEvent) {
        if (isTerminated) return
        when (val result = emit(event)) {
            is EventEmission.Enqueued -> {
                remaining = result.remaining
                remainingMeasuredAt = clock.now()
                if (shedDeltas > 0 && !isUnderPressure) {
                    AppLog.stream.notice { "Event buffer pressure eased: shedDeltas=$shedDeltas shedBatches=$shedBatches" }
                    shedDeltas = 0
                    shedBatches = 0
                }
            }
            EventEmission.Dropped -> {
                AppLog.stream.notice { "Event buffer overflow: dropped=1 shedDeltas=$shedDeltas shedBatches=$shedBatches" }
                terminate()
            }
            EventEmission.Terminated -> terminate()
        }
    }

    private fun terminate() {
        isTerminated = true
        flushJob?.cancel()
        flushJob = null
        pending.clear()
        liveText.clear()
        discarded.clear()
    }

    companion object {
        /** The event stream's buffer size. */
        const val BUFFER_CAPACITY = 128
        private const val BATCH_LIMIT = 256
        private const val OFFSCREEN_PART_BYTE_LIMIT = 512 * 1024
        private const val OFFSCREEN_PART_LIMIT = 32
        private const val UNFINISHED_PART_LIMIT = 1024
    }
}
