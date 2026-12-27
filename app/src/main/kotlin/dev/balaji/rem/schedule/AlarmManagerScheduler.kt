package dev.balaji.rem.schedule

import android.content.Context
import android.util.Log
import dev.balaji.rem.core.Alarm
import dev.balaji.rem.core.RemSettings
import dev.balaji.rem.core.RingLimits
import dev.balaji.rem.core.SchedulePlan
import dev.balaji.rem.core.ScheduledRing
import dev.balaji.rem.core.SleepSession
import dev.balaji.rem.core.checkMissed
import dev.balaji.rem.core.dueBy
import dev.balaji.rem.core.planSchedule
import dev.balaji.rem.data.AlarmRepository
import dev.balaji.rem.data.RingStateStore
import dev.balaji.rem.data.RingingRecord
import dev.balaji.rem.data.SettingsRepository
import dev.balaji.rem.data.SleepSessionRepository
import dev.balaji.rem.ring.AlarmNotifier
import dev.balaji.rem.ring.MissedAlarm
import dev.balaji.rem.ring.MissedReason
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The real scheduler. Every reschedule rebuilds the AlarmManager entries from the stored
 * alarms, the sleep session and the settings, so running it twice changes nothing.
 */
class AlarmManagerScheduler(
    context: Context,
    private val alarms: AlarmRepository,
    private val sessions: SleepSessionRepository,
    private val settings: SettingsRepository,
    private val ringState: RingStateStore,
    private val notifier: AlarmNotifier,
    private val clock: Clock,
    private val scope: CoroutineScope,
) : AlarmScheduler {
    private val alarmClocks = AlarmClocks(context)
    private val mutex = Mutex()

    /** Rings that looked missed and wait for a second look, and the ones that have had it. */
    private val awaitingConfirmation: MutableSet<ScheduledRing> = ConcurrentHashMap.newKeySet()
    private val confirmedMissed: MutableSet<ScheduledRing> = ConcurrentHashMap.newKeySet()

    /** The catch-up entry of an overdue ring: when it fires, and how many were set for that ring so far. */
    private class CatchUp(val at: Instant, val attempt: Int)

    /** Only touched under [mutex]. */
    private val catchUps = mutableMapOf<ScheduledRing, CatchUp>()
    private val retryPending = AtomicBoolean(false)
    private val currentPlan = MutableStateFlow(SchedulePlan())

    override val plan: StateFlow<SchedulePlan> = currentPlan.asStateFlow()

    init {
        // Reschedule triggers: the scheduler watches the repositories, the repositories do
        // not know the scheduler exists. The dependency points one way, so there is no
        // cycle, and a new writer cannot forget to reschedule. The scheduler's own writes
        // (ending a stale session, disabling a missed one-shot alarm, dropping the late
        // consent of a switched-off alarm) come back through
        // these flows and cause one more run, which finds nothing left to change.
        // The ringing record and the snoozed rings are watched because a one-shot alarm leaves
        // the plan while it rings or is snoozed.
        scope.launch {
            combine(alarms.alarms, sessions.session, settings.settings, ringState.ringing, ringState.snoozed) { _, _, _, _, _ -> }
                // A read that fails ends the flow. Without a new collection, later edits would never be scheduled.
                .retryWhen { cause, _ ->
                    Log.e(TAG, "Watching the stores failed, starting again", cause)
                    delay(RETRY_DELAY.toMillis())
                    true
                }
                .conflate()
                .collect {
                    // A failed run must not end the collection. rescheduleAll tries again by itself.
                    logFailure("reschedule after a change") { rescheduleAll() }
                }
        }
    }

    override suspend fun rescheduleAll() {
        try {
            rebuild()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // After a reboot AlarmManager holds nothing, so waiting for the next change could lose an alarm.
            retryLater()
            throw e
        }
    }

    private fun retryLater() {
        if (!retryPending.compareAndSet(false, true)) return
        scope.launch {
            delay(RETRY_DELAY.toMillis())
            retryPending.set(false)
            logFailure("reschedule after a failed one") { rescheduleAll() }
        }
    }

    private suspend fun rebuild() {
        mutex.withLock {
            // Arming comes first. Every bookkeeping step around it is best effort, so a
            // write that fails, for example on a full disk, cannot keep the alarms from being set.
            logFailure("in-flight wait") { awaitRingInFlight() }
            val now = clock.instant()
            val activeSession = activeSession(now)
            // The ring in progress and the snoozed ones. A snoozed ring has not ended.
            val live = readOr(null) { ringState.currentRinging() }
            val ringing = listOfNotNull(live) + readOr(emptyList()) { ringState.currentSnoozed() }
            val fired = firedRecords(now)
            val previous = readOr(emptyList()) { ringState.scheduled() }
            val check = checkMissed(previous, fired, now)
            val stored = alarms.all()
            val owed = catchUp(check.missed + check.pending, stored, ringing, somethingRings = live != null, now)
            val (missed, unconfirmed) = (check.missed - owed).partition { it in confirmedMissed }
            reportMissed(missed, ringing)
            // Reported or no longer overdue. Only a ring confirmed while this run was under way stays.
            confirmedMissed.retainAll(unconfirmed.toSet())
            confirmLater(unconfirmed)

            val storedIds = stored.mapTo(mutableSetOf()) { it.id }
            // A switched-off alarm needs no fired record. Without one, switching it back on plans its next real occurrence.
            val enabledIds = stored.filter { it.enabled }.mapTo(mutableSetOf()) { it.id }
            logFailure("fired cleanup") { ringState.retainFired(enabledIds) }
            val session = activeSession?.let { withoutLateConsentOf(it, it.acceptedLate.keys - enabledIds) }
            // A one-shot alarm that is ringing or snoozed has no next occurrence. The ring disables it when it is dismissed.
            // Neither has one that is overdue and about to be caught up.
            // Once it has been edited to another time it is a new occurrence and is planned like any other.
            val open = ringing.map { it.alarmId to it.deadline } + owed.map { it.alarmId to it.deadline }
            val candidates = stored.filterNot { alarm ->
                alarm.isOneShot && open.any { (id, deadline) -> alarm.isOccurrence(id, deadline) }
            }
            val current = readOr(RemSettings.DEFAULT) { settings.current() }
            val firedOccurrences = fired.filter { (id, deadline) -> stored.any { it.isOccurrence(id, deadline) } }
            // The previous rings keep a late ring planned between its deadline and its ring time.
            val plan = planSchedule(candidates, session, current, clock, firedOccurrences, previous)

            val plannedIds = plan.rings.mapTo(mutableSetOf()) { it.alarmId }
            (storedIds + previous.map { it.alarmId } - plannedIds).forEach { alarmClocks.cancel(it) }
            // Without the exact alarm permission nothing can be set. The rings are still
            // persisted, so each one that passes is reported as missed.
            // One entry that cannot be set must not keep the others from being set.
            var failure: RuntimeException? = null
            if (alarmClocks.canSchedule()) {
                for (ring in plan.rings) {
                    try {
                        alarmClocks.set(ring.toScheduledRing())
                    } catch (e: RuntimeException) {
                        failure = e
                    }
                }
            }

            logFailure("scheduled rings") {
                ringState.setScheduled(plan.rings.map { it.toScheduledRing() } + owed + (check.pending - owed) + unconfirmed)
            }
            currentPlan.value = plan
            failure?.let { throw it }
        }
    }

    /**
     * Rings an overdue ring late instead of giving it up. That covers a device that was off
     * or restarting at the ring time, a ringing service that did not start, and an alarm
     * that came due while another one rang. Each gets a catch-up entry a few seconds ahead,
     * because only an alarm clock entry may start the ringing service. While another alarm
     * rings no entry is set. The end of that ring runs a reschedule, which sets it.
     *
     * Returns the rings that are still owed. The others in [overdue] are more than
     * [RingLimits.MAX_RING] late, used up their attempts, belong to an alarm that was
     * edited, switched off or is ringing already, or cannot be set.
     */
    private fun catchUp(
        overdue: List<ScheduledRing>,
        stored: List<Alarm>,
        ringing: List<RingingRecord>,
        somethingRings: Boolean,
        now: Instant,
    ): Set<ScheduledRing> {
        val allowed = alarmClocks.canSchedule()
        val owed = overdue.filterTo(mutableSetOf()) { ring ->
            val last = catchUps[ring]
            allowed && now < ring.dueBy.plus(RingLimits.MAX_RING) &&
                (last == null || last.attempt < MAX_CATCH_UPS || last.at > now) &&
                stored.any { it.enabled && it.isOccurrence(ring.alarmId, ring.deadline) } &&
                ringing.none { it.alarmId == ring.alarmId }
        }
        // It rang after all, or its alarm changed. A ring that used up its attempts stays, so it does not start over.
        val over = catchUps.keys.filter { somethingRings || it !in overdue || (it !in owed && catchUps.getValue(it).at > now) }
        for (ring in over) {
            catchUps -= ring
            alarmClocks.cancelCatchUp(ring.alarmId)
        }
        if (somethingRings) return owed
        for (ring in owed) {
            val last = catchUps[ring]
            if (last != null && last.at > now) continue
            val at = now.plus(if (last == null) CATCH_UP_DELAY else CATCH_UP_RETRY_DELAY)
            try {
                alarmClocks.setCatchUp(ring, at)
                catchUps[ring] = CatchUp(at, (last?.attempt ?: 0) + 1)
            } catch (e: RuntimeException) {
                Log.e(TAG, "Catch-up entry was not set", e)
                retryLater()
            }
        }
        return owed
    }

    /** Null, and nothing is set, when exact alarms are not allowed. The reliability screen shows that check. */
    override suspend fun scheduleTestAlarm(): Instant? {
        if (!alarmClocks.canSchedule()) return null
        val ringAt = clock.instant().plus(AlarmBroadcast.TEST_ALARM_DELAY).truncatedTo(ChronoUnit.MILLIS)
        alarmClocks.set(ScheduledRing(AlarmBroadcast.TEST_ALARM_ID, ringAt, ringAt))
        return ringAt
    }

    /**
     * Setting an alarm clock entry again cancels the entry it replaces. If a ring became
     * due a moment ago and its broadcast has not reached [AlarmReceiver] yet, replacing its
     * entry now could cancel that ring. So wait until it has had [IN_FLIGHT_WINDOW] to
     * arrive. The receiver records the fire without taking the lock, and the plan made
     * after the wait sees it.
     */
    private suspend fun awaitRingInFlight() {
        val now = clock.instant()
        val fired = ringState.lastFired()
        val settled = ringState.scheduled()
            .filter { ring -> ring.ringAt <= now && fired[ring.alarmId].let { it == null || it < ring.deadline } }
            .maxOfOrNull { it.ringAt.plus(IN_FLIGHT_WINDOW) } ?: return
        delay(Duration.between(now, settled).toMillis())
    }

    /**
     * The stored fired deadlines. The receiver writes one when a ring starts, and a ring
     * starts at most the largest early window before its deadline. A late ring starts after
     * its deadline, so its record is behind the clock. A record further ahead than the
     * largest early window was written under a clock that has since moved back. It would make the
     * plan skip real occurrences, so it is deleted.
     */
    private suspend fun firedRecords(now: Instant): Map<Long, Instant> {
        val horizon = now.plus(MAX_FIRED_AHEAD)
        val records = readOr(emptyMap()) { ringState.lastFired() }
        val (stale, sound) = records.entries.partition { it.value > horizon }
        stale.forEach { logFailure("stale fired record") { ringState.removeFired(it.key) } }
        return sound.associate { it.key to it.value }
    }

    /**
     * Whether [deadline] is still an occurrence of this alarm with id [alarmId]. A fired
     * deadline that lies ahead makes the plan skip to the occurrence after it. Once the
     * alarm has been edited to another time or other days, the record belongs to an
     * occurrence that no longer exists, and it must not hide the new one.
     */
    private fun Alarm.isOccurrence(alarmId: Long, deadline: Instant): Boolean =
        id == alarmId && hasOccurrenceAt(deadline, clock.zone)

    /**
     * Consent to a late ring ends when its alarm is switched off or deleted. Switching the
     * alarm back on between the deadline and the late ring would otherwise bring that ring
     * back, where it should plan its next real occurrence. Returns the session without them.
     */
    private suspend fun withoutLateConsentOf(session: SleepSession, alarmIds: Set<Long>): SleepSession {
        if (alarmIds.isEmpty()) return session
        alarmIds.forEach { logFailure("late consent cleanup") { sessions.revokeLate(it) } }
        return session.copy(acceptedLate = session.acceptedLate - alarmIds)
    }

    /** A session that cannot be read or ended counts as none, so the alarms ring at their deadlines. */
    private suspend fun activeSession(now: Instant): SleepSession? {
        val session = readOr(null) { sessions.current() } ?: return null
        if (session.isActive(now)) return session
        logFailure("stale session") { sessions.end() }
        return null
    }

    /**
     * Reports rings whose deadline passed without a fire and that [catchUp] gave up, for
     * example because the device was off for long. A one-shot alarm among them is disabled, as its only occurrence is over,
     * unless it has been edited to another time since. An alarm that was deleted or
     * switched off in the meantime is not reported, and neither is one that is ringing or snoozed.
     */
    private suspend fun reportMissed(missed: List<ScheduledRing>, ringing: List<RingingRecord>) {
        for (ring in missed) {
            if (ringing.any { it.alarmId == ring.alarmId }) continue
            logFailure("missed report") {
                val alarm = alarms.get(ring.alarmId)?.takeIf { it.enabled } ?: return@logFailure
                notifier.notifyMissed(MissedAlarm(alarm.id, alarm.label, ring.deadline, MissedReason.NOT_FIRED))
                if (alarm.isOneShot && alarm.isOccurrence(ring.alarmId, ring.deadline)) alarms.setEnabled(alarm.id, false)
            }
        }
    }

    /**
     * A ring that looks missed is only reported by a later run. Right after a process
     * start or a clock jump the alarm broadcast may still be waiting behind this very
     * run, and reporting now would post a false notification and could switch off a
     * one-shot alarm that is about to ring. The rings stay in the persisted list meanwhile.
     */
    private fun confirmLater(rings: List<ScheduledRing>) {
        val fresh = rings.filter { awaitingConfirmation.add(it) }
        if (fresh.isEmpty()) return
        scope.launch {
            delay(MISSED_CONFIRM_DELAY.toMillis())
            confirmedMissed += fresh
            awaitingConfirmation -= fresh.toSet()
            logFailure("reschedule for the missed check") { rescheduleAll() }
        }
    }

    private suspend fun <T> readOr(default: T, read: suspend () -> T): T =
        try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Read failed, going on with a default", e)
            default
        }

    private suspend fun logFailure(what: String, step: suspend () -> Unit) {
        try {
            step()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed: $what", e)
        }
    }

    private companion object {
        const val TAG = "AlarmManagerScheduler"
        val IN_FLIGHT_WINDOW: Duration = Duration.ofSeconds(2)
        val MISSED_CONFIRM_DELAY: Duration = Duration.ofSeconds(5)

        /** Long enough for a broadcast that is still queued to arrive first. */
        val CATCH_UP_DELAY: Duration = Duration.ofSeconds(5)
        val CATCH_UP_RETRY_DELAY: Duration = Duration.ofSeconds(30)
        const val MAX_CATCH_UPS = 10
        val RETRY_DELAY: Duration = Duration.ofSeconds(30)
        val MAX_FIRED_AHEAD: Duration = Duration.ofMinutes(RemSettings.EARLY_WINDOW_MINUTES.last.toLong())
    }
}
