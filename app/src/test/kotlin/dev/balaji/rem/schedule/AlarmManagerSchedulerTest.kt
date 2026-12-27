package dev.balaji.rem.schedule

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.balaji.rem.core.Alarm
import dev.balaji.rem.core.DeadlineReason
import dev.balaji.rem.core.RepeatDays
import dev.balaji.rem.core.ScheduledRing
import dev.balaji.rem.core.WakeExplanation
import dev.balaji.rem.data.AlarmRepository
import dev.balaji.rem.data.RingingRecord
import dev.balaji.rem.data.SettingsRepository
import dev.balaji.rem.data.SleepSessionRepository
import dev.balaji.rem.data.fake.InMemoryAlarmRepository
import dev.balaji.rem.data.fake.InMemoryRingStateStore
import dev.balaji.rem.data.fake.InMemorySettingsRepository
import dev.balaji.rem.data.fake.InMemorySleepSessionRepository
import dev.balaji.rem.ring.MissedAlarm
import dev.balaji.rem.ring.MissedReason
import dev.balaji.rem.ui.AppLinks
import dev.balaji.rem.ui.navigation.AlarmEditorRoute
import dev.balaji.rem.ui.navigation.ReliabilityRoute
import dev.balaji.rem.testing.MutableClock
import java.io.IOException
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AlarmManagerSchedulerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    private val toronto = ZoneId.of("America/Toronto")

    // A Wednesday evening.
    private val clock = MutableClock(at("2026-01-14T23:00"), toronto)

    private val alarms = InMemoryAlarmRepository()
    private val sessions = InMemorySleepSessionRepository()
    private val settings = InMemorySettingsRepository()
    private val ringState = InMemoryRingStateStore()
    private val notifier = RecordingNotifier()

    private val sevenDaily = Alarm(time = LocalTime.of(7, 0), label = "work", repeatDays = RepeatDays.EVERY_DAY)
    private val sevenOnce = Alarm(time = LocalTime.of(7, 0), label = "flight")

    @Before
    fun allowExactAlarms() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    private fun at(local: String, zone: ZoneId = toronto): Instant = LocalDateTime.parse(local).atZone(zone).toInstant()

    private fun TestScope.scheduler() =
        AlarmManagerScheduler(context, alarms, sessions, settings, ringState, notifier, clock, backgroundScope)
            .also { runCurrent() }

    /** Lets the second look at rings that seemed missed happen. It comes a few seconds after the first. */
    private fun TestScope.confirmMissed() {
        advanceTimeBy(10_000)
        runCurrent()
    }

    /** What AlarmManager holds, read back from the PendingIntents, ordered by alarm id. */
    private fun alarmClocks(): List<ScheduledRing> =
        shadowOf(alarmManager).scheduledAlarms
            .map { shadowOf(it.operation).savedIntent.scheduledRingOrNull()!! }
            .sortedBy { it.alarmId }

    @Test
    fun `an enabled alarm becomes one alarm clock entry at its deadline`() = runTest {
        val scheduler = scheduler()

        val id = alarms.upsert(sevenDaily)
        alarms.upsert(sevenDaily.copy(time = LocalTime.of(6, 0), enabled = false))
        runCurrent()

        val ring = ScheduledRing(id, at("2026-01-15T07:00"), at("2026-01-15T07:00"))
        assertEquals(listOf(ring), alarmClocks())
        assertEquals(listOf(ring), ringState.scheduled())
        assertEquals(ring, scheduler.plan.value.next?.toScheduledRing())

        val next = alarmManager.nextAlarmClock
        assertEquals(ring.ringAt.toEpochMilli(), next.triggerTime)
        assertEquals(AlarmEditorRoute(id), AppLinks.routeFor(shadowOf(next.showIntent).savedIntent))
    }

    @Test
    fun `each alarm gets its own entry and its own show intent`() = runTest {
        scheduler()

        val late = alarms.upsert(sevenDaily)
        val early = alarms.upsert(sevenOnce.copy(time = LocalTime.of(6, 0)))
        runCurrent()

        assertEquals(listOf(late, early), alarmClocks().map { it.alarmId })
        val next = alarmManager.nextAlarmClock
        assertEquals(at("2026-01-15T06:00").toEpochMilli(), next.triggerTime)
        assertEquals(AlarmEditorRoute(early), AppLinks.routeFor(shadowOf(next.showIntent).savedIntent))
    }

    @Test
    fun `starting a sleep session moves the ring to a cycle boundary and cancelling moves it back`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()
        val deadline = at("2026-01-15T07:00")

        sessions.start(clock.instant())
        runCurrent()

        assertEquals(listOf(ScheduledRing(id, at("2026-01-15T06:45"), deadline)), alarmClocks())
        assertEquals(at("2026-01-15T06:45").toEpochMilli(), alarmManager.nextAlarmClock.triggerTime)
        assertEquals(WakeExplanation.Cycles(5, 15), scheduler.plan.value.forAlarm(id)?.explanation)

        sessions.end()
        runCurrent()

        assertEquals(listOf(ScheduledRing(id, deadline, deadline)), alarmClocks())
        assertEquals(deadline.toEpochMilli(), alarmManager.nextAlarmClock.triggerTime)
        assertEquals(WakeExplanation.AtDeadline(DeadlineReason.NO_SESSION), scheduler.plan.value.forAlarm(id)?.explanation)
    }

    @Test
    fun `a settings change moves the ring`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        sessions.start(clock.instant())
        runCurrent()

        settings.update { it.copy(fallAsleepMinutes = 30) }
        runCurrent()

        assertEquals(WakeExplanation.Cycles(5, 0), scheduler.plan.value.forAlarm(id)?.explanation)
        assertEquals(at("2026-01-15T07:00").toEpochMilli(), alarmManager.nextAlarmClock.triggerTime)
    }

    @Test
    fun `switching an alarm off or deleting it cancels its entry`() = runTest {
        val scheduler = scheduler()
        val first = alarms.upsert(sevenDaily)
        val second = alarms.upsert(sevenDaily.copy(time = LocalTime.of(8, 0)))
        runCurrent()
        assertEquals(listOf(first, second), alarmClocks().map { it.alarmId })

        alarms.setEnabled(first, false)
        runCurrent()
        assertEquals(listOf(second), alarmClocks().map { it.alarmId })
        assertNull(scheduler.plan.value.forAlarm(first))

        alarms.delete(second)
        runCurrent()
        assertTrue(alarmClocks().isEmpty())
        assertNull(alarmManager.nextAlarmClock)
        assertTrue(ringState.scheduled().isEmpty())
    }

    @Test
    fun `an entry left behind by an earlier process is cancelled when its alarm is off`() = runTest {
        val id = alarms.upsert(sevenDaily.copy(enabled = false))
        AlarmClocks(context).set(ScheduledRing(id, at("2026-01-15T07:00"), at("2026-01-15T07:00")))

        scheduler()

        assertTrue(alarmClocks().isEmpty())
    }

    @Test
    fun `an alarm that rang early is not set again for the same deadline`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        sessions.start(clock.instant())
        runCurrent()
        val deadline = at("2026-01-15T07:00")

        clock.now = at("2026-01-15T06:45:01")
        ringState.markFired(id, deadline)
        scheduler.rescheduleAll()

        val tomorrow = at("2026-01-16T07:00")
        assertEquals(listOf(ScheduledRing(id, tomorrow, tomorrow)), alarmClocks())
        assertTrue(notifier.missed.isEmpty())
    }

    @Test
    fun `an alarm edited after it rang early rings again at its new time`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        sessions.start(clock.instant())
        runCurrent()
        clock.now = at("2026-01-15T06:50")
        ringState.markFired(id, at("2026-01-15T07:00"))
        scheduler.rescheduleAll()

        alarms.upsert(sevenDaily.copy(id = id, time = LocalTime.of(6, 55)))
        runCurrent()

        val today = at("2026-01-15T06:55")
        assertEquals(listOf(ScheduledRing(id, today, today)), alarmClocks())
    }

    @Test
    fun `a deadline that passed without a fire is reported once and the next occurrence is set`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()

        clock.now = at("2026-01-15T09:00")
        scheduler.rescheduleAll()
        scheduler.rescheduleAll()
        assertTrue("the first look only notes the ring", notifier.missed.isEmpty())
        confirmMissed()
        scheduler.rescheduleAll()

        assertEquals(listOf(MissedAlarm(id, "work", at("2026-01-15T07:00"), MissedReason.NOT_FIRED)), notifier.missed)
        val tomorrow = at("2026-01-16T07:00")
        assertEquals(listOf(ScheduledRing(id, tomorrow, tomorrow)), alarmClocks())
    }

    @Test
    fun `a missed one-shot alarm is switched off instead of moving to the next day`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenOnce)
        runCurrent()

        clock.now = at("2026-01-15T09:00")
        scheduler.rescheduleAll()
        confirmMissed()

        assertEquals(listOf(MissedAlarm(id, "flight", at("2026-01-15T07:00"), MissedReason.NOT_FIRED)), notifier.missed)
        assertEquals(false, alarms.get(id)?.enabled)
        assertTrue(alarmClocks().isEmpty())
        assertNull(scheduler.plan.value.forAlarm(id))
    }

    @Test
    fun `a ring that fired is not reported when its deadline has passed`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()

        ringState.markFired(id, at("2026-01-15T07:00"))
        clock.now = at("2026-01-15T09:00")
        scheduler.rescheduleAll()

        assertTrue(notifier.missed.isEmpty())
    }

    @Test
    fun `an overdue ring is kept for a later check and reported once it is 30 minutes late`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()
        val deadline = at("2026-01-15T07:00")

        clock.now = at("2026-01-15T07:00:30")
        scheduler.rescheduleAll()

        assertTrue(notifier.missed.isEmpty())
        assertTrue(ScheduledRing(id, deadline, deadline) in ringState.scheduled())

        clock.now = at("2026-01-15T07:31")
        scheduler.rescheduleAll()
        confirmMissed()

        assertEquals(listOf(deadline), notifier.missed.map { it.deadline })
        assertFalse(ScheduledRing(id, deadline, deadline) in ringState.scheduled())
    }

    @Test
    fun `an alarm that was switched off after it was scheduled is not reported`() = runTest {
        val id = alarms.upsert(sevenDaily.copy(enabled = false))
        ringState.setScheduled(listOf(ScheduledRing(id, at("2026-01-15T07:00"), at("2026-01-15T07:00"))))
        clock.now = at("2026-01-15T09:00")

        scheduler()
        confirmMissed()

        assertTrue(notifier.missed.isEmpty())
        assertTrue(ringState.scheduled().isEmpty())
    }

    @Test
    fun `a ring that just became due is not replaced until its broadcast had time to arrive`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()
        val deadline = at("2026-01-15T07:00")
        val due = ScheduledRing(id, deadline, deadline)

        clock.now = deadline.plusMillis(500)
        val reschedule = launch { scheduler.rescheduleAll() }
        runCurrent()

        assertTrue(reschedule.isActive)
        assertEquals(listOf(due), alarmClocks())

        // The receiver records the fire while the reschedule waits.
        ringState.markFired(id, deadline)
        advanceUntilIdle()

        val tomorrow = at("2026-01-16T07:00")
        assertTrue(reschedule.isCompleted)
        assertEquals(listOf(ScheduledRing(id, tomorrow, tomorrow)), alarmClocks())
        assertTrue(notifier.missed.isEmpty())
    }

    @Test
    fun `a one-shot alarm leaves the plan while it rings`() = runTest {
        val scheduler = scheduler()
        val once = alarms.upsert(sevenOnce)
        val daily = alarms.upsert(sevenDaily.copy(time = LocalTime.of(8, 0)))
        runCurrent()
        val deadline = at("2026-01-15T07:00")

        clock.now = deadline.plusSeconds(5)
        ringState.markFired(once, deadline)
        ringState.setRinging(RingingRecord(once, startedAt = deadline, ringAt = deadline, deadline = deadline))
        runCurrent()

        assertEquals(listOf(daily), alarmClocks().map { it.alarmId })
        assertNull(scheduler.plan.value.forAlarm(once))
    }

    @Test
    fun `a one-shot alarm moved to another time while it rings is planned at the new time`() = runTest {
        val scheduler = scheduler()
        val once = alarms.upsert(sevenOnce)
        runCurrent()
        val deadline = at("2026-01-15T07:00")
        clock.now = deadline.plusSeconds(5)
        ringState.markFired(once, deadline)
        ringState.setRinging(RingingRecord(once, startedAt = deadline, ringAt = deadline, deadline = deadline))
        runCurrent()

        alarms.upsert(sevenOnce.copy(id = once, time = LocalTime.of(7, 30)))
        runCurrent()

        val moved = at("2026-01-15T07:30")
        assertEquals(listOf(ScheduledRing(once, moved, moved)), alarmClocks())
        assertEquals(moved, scheduler.plan.value.forAlarm(once)?.ringAt)
    }

    @Test
    fun `a ring that looked missed is not reported when its fire arrives before the second look`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenOnce)
        runCurrent()
        val deadline = at("2026-01-15T07:00")

        // The clock jumps past the deadline. The clock-change reschedule runs before the alarm broadcast.
        clock.now = at("2026-01-15T07:05")
        scheduler.rescheduleAll()
        assertTrue(notifier.missed.isEmpty())
        assertEquals(true, alarms.get(id)?.enabled)

        ringState.markFired(id, deadline)
        ringState.setRinging(RingingRecord(id, startedAt = clock.now, ringAt = deadline, deadline = deadline))
        confirmMissed()

        assertTrue(notifier.missed.isEmpty())
        assertEquals(true, alarms.get(id)?.enabled)
    }

    @Test
    fun `the alarm that is ringing is never reported as missed or switched off`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenOnce)
        runCurrent()
        val deadline = at("2026-01-15T07:00")

        // Ringing, but the fired record could not be written.
        clock.now = at("2026-01-15T07:05")
        ringState.setRinging(RingingRecord(id, startedAt = deadline, ringAt = deadline, deadline = deadline))
        scheduler.rescheduleAll()
        confirmMissed()

        assertTrue(notifier.missed.isEmpty())
        assertEquals(true, alarms.get(id)?.enabled)
    }

    @Test
    fun `a missed one-shot alarm that was moved to a new time since stays on and is set`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenOnce)
        runCurrent()
        // Nothing reschedules between the missed deadline and the edit.
        clock.now = at("2026-01-15T09:00")

        alarms.upsert(sevenOnce.copy(id = id, time = LocalTime.of(10, 0)))
        runCurrent()
        confirmMissed()

        assertEquals(listOf(at("2026-01-15T07:00")), notifier.missed.map { it.deadline })
        assertEquals(true, alarms.get(id)?.enabled)
        val moved = at("2026-01-15T10:00")
        assertEquals(listOf(ScheduledRing(id, moved, moved)), alarmClocks())
        assertEquals(moved, scheduler.plan.value.forAlarm(id)?.ringAt)
    }

    @Test
    fun `a fired record left far ahead by a clock that moved back is dropped`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()

        // The alarm rang while the clock said Friday. The clock is back at Wednesday night.
        ringState.markFired(id, at("2026-01-16T07:00"))
        scheduler.rescheduleAll()

        val thursday = at("2026-01-15T07:00")
        assertEquals(listOf(ScheduledRing(id, thursday, thursday)), alarmClocks())
        assertTrue(ringState.lastFired().isEmpty())
    }

    @Test
    fun `a fired record up to the largest early window ahead is kept`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()
        val deadline = at("2026-01-15T07:00")

        clock.now = at("2026-01-15T05:30")
        ringState.markFired(id, deadline)
        scheduler.rescheduleAll()

        val tomorrow = at("2026-01-16T07:00")
        assertEquals(listOf(ScheduledRing(id, tomorrow, tomorrow)), alarmClocks())
        assertEquals(mapOf(id to deadline), ringState.lastFired())
    }

    @Test
    fun `a one-shot alarm switched back on after its early ring is planned for the deadline still ahead`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenOnce)
        runCurrent()
        val deadline = at("2026-01-15T07:00")

        // It rang early at 06:45, was dismissed and so switched off.
        clock.now = at("2026-01-15T06:47")
        ringState.markFired(id, deadline)
        alarms.setEnabled(id, false)
        runCurrent()
        assertTrue(ringState.lastFired().isEmpty())

        alarms.setEnabled(id, true)
        runCurrent()

        assertEquals(listOf(ScheduledRing(id, deadline, deadline)), alarmClocks())
        assertEquals(deadline, scheduler.plan.value.forAlarm(id)?.ringAt)
    }

    @Test
    fun `alarms are still set when the bookkeeping around them fails`() = runTest {
        val stale = clock.instant().minusSeconds(17 * 3600)
        val brokenSessions = object : SleepSessionRepository by sessions {
            override suspend fun end(): Unit = throw IOException("disk full")
        }
        val brokenRingState = object : dev.balaji.rem.data.RingStateStore by ringState {
            override suspend fun retainFired(alarmIds: Set<Long>): Unit = throw IOException("disk full")

            override suspend fun setScheduled(rings: List<ScheduledRing>): Unit = throw IOException("disk full")
        }
        sessions.start(stale)
        val id = alarms.upsert(sevenDaily)
        val scheduler =
            AlarmManagerScheduler(context, alarms, brokenSessions, settings, brokenRingState, notifier, clock, backgroundScope)
        runCurrent()

        scheduler.rescheduleAll()

        val ring = ScheduledRing(id, at("2026-01-15T07:00"), at("2026-01-15T07:00"))
        assertEquals(listOf(ring), alarmClocks())
        // The session that could not be ended does not shape the ring either.
        assertEquals(WakeExplanation.AtDeadline(DeadlineReason.NO_SESSION), scheduler.plan.value.forAlarm(id)?.explanation)
        assertEquals(stale, sessions.current()?.startedAt)
    }

    @Test
    fun `the watchdog entry of a live ring is not touched by a reschedule and can be cancelled`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()
        val deadline = at("2026-01-15T07:00")
        val clocks = AlarmClocks(context)

        assertTrue(clocks.arm(ScheduledRing(id, deadline, deadline), clock.instant().plusSeconds(60)))
        scheduler.rescheduleAll()
        alarms.setEnabled(id, false)
        runCurrent()

        val left = shadowOf(alarmManager).scheduledAlarms.single()
        assertEquals(AlarmBroadcast.ACTION_RESUME, shadowOf(left.operation).savedIntent.action)
        assertEquals(clock.instant().plusSeconds(60).toEpochMilli(), alarmManager.nextAlarmClock.triggerTime)

        clocks.cancel()
        assertNull(alarmManager.nextAlarmClock)

        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertFalse(clocks.arm(ScheduledRing(id, deadline, deadline), clock.instant().plusSeconds(60)))
    }

    @Test
    fun `a snoozed one-shot alarm stays out of the plan and is never reported as missed`() = runTest {
        val scheduler = scheduler()
        val once = alarms.upsert(sevenOnce)
        val daily = alarms.upsert(sevenDaily.copy(time = LocalTime.of(8, 0)))
        runCurrent()
        val deadline = at("2026-01-15T07:00")

        clock.now = deadline.plusSeconds(5)
        val record = RingingRecord(once, startedAt = deadline, ringAt = deadline, deadline = deadline)
        ringState.setRinging(record)
        ringState.snooze(record, record.copy(snoozes = 1, snoozedUntil = deadline.plusSeconds(300)))
        runCurrent()
        confirmMissed()

        assertEquals(listOf(daily), alarmClocks().map { it.alarmId })
        assertNull(scheduler.plan.value.forAlarm(once))
        assertTrue(notifier.missed.isEmpty())
        assertEquals(true, alarms.get(once)?.enabled)
    }

    @Test
    fun `the entry of a snoozed ring is not touched by a reschedule and can be cancelled`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()
        val deadline = at("2026-01-15T07:00")
        val clocks = AlarmClocks(context)
        val until = clock.instant().plusSeconds(300)

        assertTrue(clocks.setSnooze(ScheduledRing(id, deadline, deadline), until))
        scheduler.rescheduleAll()
        alarms.setEnabled(id, false)
        runCurrent()

        val left = shadowOf(alarmManager).scheduledAlarms.single()
        assertEquals(AlarmBroadcast.ACTION_SNOOZE_END, shadowOf(left.operation).savedIntent.action)
        assertEquals(until.toEpochMilli(), alarmManager.nextAlarmClock.triggerTime)

        clocks.cancel()
        clocks.cancelSnooze(id + 1)
        assertEquals("the watchdog and other alarms have their own entries", 1, shadowOf(alarmManager).scheduledAlarms.size)
        clocks.cancelSnooze(id)
        assertNull(alarmManager.nextAlarmClock)
    }

    @Test
    fun `a session older than 16 hours is ended`() = runTest {
        sessions.start(clock.instant().minusSeconds(17 * 3600))
        val id = alarms.upsert(sevenDaily)

        val scheduler = scheduler()

        assertNull(sessions.current())
        assertEquals(WakeExplanation.AtDeadline(DeadlineReason.NO_SESSION), scheduler.plan.value.forAlarm(id)?.explanation)
    }

    @Test
    fun `a timezone change keeps the wall clock time`() = runTest {
        val scheduler = scheduler()
        val id = alarms.upsert(sevenDaily)
        runCurrent()

        val vancouver = ZoneId.of("America/Vancouver")
        clock.currentZone = vancouver
        scheduler.rescheduleAll()

        val deadline = at("2026-01-15T07:00", vancouver)
        assertEquals(listOf(ScheduledRing(id, deadline, deadline)), alarmClocks())
        assertTrue(notifier.missed.isEmpty())
    }

    @Test
    fun `nothing is set while exact alarms are not allowed, and the plan is still published`() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val scheduler = scheduler()

        val id = alarms.upsert(sevenDaily)
        runCurrent()
        assertNull("the caller is told that nothing was set", scheduler.scheduleTestAlarm())

        assertTrue(alarmClocks().isEmpty())
        assertEquals(at("2026-01-15T07:00"), scheduler.plan.value.forAlarm(id)?.ringAt)

        // The permission broadcast leads to a reschedule, which then sets the alarm.
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        scheduler.rescheduleAll()

        assertEquals(listOf(id), alarmClocks().map { it.alarmId })
    }

    @Test
    fun `the test alarm rings in one minute and a reschedule leaves it alone`() = runTest {
        val scheduler = scheduler()

        val ringAt = scheduler.scheduleTestAlarm()!!

        val test = ScheduledRing(AlarmBroadcast.TEST_ALARM_ID, ringAt, ringAt)
        assertEquals(clock.instant().plus(AlarmBroadcast.TEST_ALARM_DELAY), ringAt)
        assertEquals(listOf(test), alarmClocks())
        assertEquals(ReliabilityRoute, AppLinks.routeFor(shadowOf(alarmManager.nextAlarmClock.showIntent).savedIntent))

        val id = alarms.upsert(sevenDaily)
        runCurrent()
        scheduler.rescheduleAll()

        assertEquals(listOf(AlarmBroadcast.TEST_ALARM_ID, id), alarmClocks().map { it.alarmId })
        assertNull(scheduler.plan.value.forAlarm(AlarmBroadcast.TEST_ALARM_ID))
        assertEquals(listOf(id), ringState.scheduled().map { it.alarmId })
    }

    /** What the device finds when it starts at [now] with [alarm] scheduled for 07:00 and never fired. */
    private suspend fun overdueAt(now: String, alarm: Alarm): ScheduledRing {
        val deadline = at("2026-01-15T07:00")
        val ring = ScheduledRing(alarms.upsert(alarm), deadline, deadline)
        ringState.setScheduled(listOf(ring))
        clock.now = at(now)
        return ring
    }

    @Test
    fun `an alarm that was due while the device restarted rings a few seconds later`() = runTest {
        val ring = overdueAt("2026-01-15T07:03", sevenDaily)

        scheduler()
        confirmMissed()

        val tomorrow = at("2026-01-16T07:00")
        assertEquals(setOf(ring, ScheduledRing(ring.alarmId, tomorrow, tomorrow)), alarmClocks().toSet())
        assertEquals(clock.now.plusSeconds(5).toEpochMilli(), alarmManager.nextAlarmClock.triggerTime)
        assertTrue(notifier.missed.isEmpty())
    }

    @Test
    fun `an overdue one-shot alarm stays on and only its overdue ring is set`() = runTest {
        val ring = overdueAt("2026-01-15T07:03", sevenOnce)

        scheduler()
        confirmMissed()

        assertEquals(listOf(ring), alarmClocks())
        assertEquals(true, alarms.get(ring.alarmId)?.enabled)
    }

    @Test
    fun `the catch-up entry goes once the ring has fired or its alarm is switched off`() = runTest {
        val ring = overdueAt("2026-01-15T07:03", sevenDaily)
        val other = alarms.upsert(sevenOnce)
        val seven = at("2026-01-15T07:00")
        ringState.setScheduled(listOf(ring, ScheduledRing(other, seven, seven)))
        val scheduler = scheduler()
        assertEquals(2, alarmClocks().count { it.deadline == seven })

        ringState.markFired(ring.alarmId, ring.deadline)
        alarms.setEnabled(other, false)
        runCurrent()
        scheduler.rescheduleAll()

        assertEquals(0, alarmClocks().count { it.deadline == seven })
    }

    @Test
    fun `an alarm that came due during another ring is set when that ring ends`() = runTest {
        val ring = overdueAt("2026-01-15T07:03", sevenOnce)
        val live = RingingRecord(alarmId = 99, startedAt = clock.now, ringAt = clock.now, deadline = clock.now)
        ringState.setRinging(live)
        scheduler()
        confirmMissed()
        assertTrue(alarmClocks().isEmpty())
        assertTrue(ring in ringState.scheduled())

        clock.now = at("2026-01-15T07:10")
        ringState.clearRinging(live)
        runCurrent()

        assertEquals(listOf(ring), alarmClocks())
        assertTrue(notifier.missed.isEmpty())
    }

    @Test
    fun `a catch-up that never leads to a ring is retried a limited number of times, then reported`() = runTest {
        val ring = overdueAt("2026-01-15T07:01", sevenOnce)
        val scheduler = scheduler()

        repeat(9) {
            clock.now = clock.now.plusSeconds(31)
            scheduler.rescheduleAll()
            assertEquals(listOf(ring), alarmClocks())
        }
        assertTrue(notifier.missed.isEmpty())
        clock.now = clock.now.plusSeconds(31)
        scheduler.rescheduleAll()
        confirmMissed()

        assertEquals(listOf(MissedReason.NOT_FIRED), notifier.missed.map { it.reason })
        assertEquals(false, alarms.get(ring.alarmId)?.enabled)
    }

    @Test
    fun `alarms that cannot be read are read again without a new trigger`() = runTest {
        val id = alarms.upsert(sevenDaily)
        var failures = 1
        val flaky = object : AlarmRepository by alarms {
            override suspend fun all(): List<Alarm> {
                if (failures-- > 0) throw IOException("disk")
                return this@AlarmManagerSchedulerTest.alarms.all()
            }
        }
        AlarmManagerScheduler(context, flaky, sessions, settings, ringState, notifier, clock, backgroundScope)
        runCurrent()
        assertTrue(alarmClocks().isEmpty())

        advanceTimeBy(31_000)

        assertEquals(listOf(id), alarmClocks().map { it.alarmId })
    }

    @Test
    fun `a store that fails while it is watched does not end the watching`() = runTest {
        var failures = 1
        val flaky = object : SettingsRepository by settings {
            override val settings = flow {
                if (failures-- > 0) throw IOException("disk")
                this@AlarmManagerSchedulerTest.settings.settings.collect { emit(it) }
            }
        }
        AlarmManagerScheduler(context, alarms, sessions, flaky, ringState, notifier, clock, backgroundScope)
        runCurrent()
        advanceTimeBy(31_000)

        val id = alarms.upsert(sevenDaily)
        runCurrent()

        assertEquals(listOf(id), alarmClocks().map { it.alarmId })
    }

    // Late option: a session at midnight has boundaries 01:45, 03:15, 04:45 and 06:15. No cycle
    // ends inside 06:00's early window, so 06:15 is offered and, once accepted, rings.
    private val sixDaily = Alarm(time = LocalTime.of(6, 0), label = "gym", repeatDays = RepeatDays.EVERY_DAY)
    private val sixOnce = Alarm(time = LocalTime.of(6, 0), label = "train")
    private val sixDeadline get() = at("2026-01-15T06:00")
    private val sixLate get() = at("2026-01-15T06:15")

    /** Stores [alarm] and starts a session at midnight with its late option accepted. */
    private suspend fun TestScope.acceptedLate(alarm: Alarm): Long {
        clock.now = at("2026-01-15T00:00")
        val id = alarms.upsert(alarm)
        sessions.start(clock.instant())
        sessions.acceptLate(id, sixDeadline)
        runCurrent()
        return id
    }

    @Test
    fun `switching an accepted alarm off and on again before its late ring plans tomorrow`() = runTest {
        val scheduler = scheduler()
        val daily = acceptedLate(sixDaily)
        val once = alarms.upsert(sixOnce)
        sessions.acceptLate(once, sixDeadline)
        runCurrent()
        assertEquals(2, alarmClocks().count { it.ringAt == sixLate })

        // The daily alarm goes off before its deadline, the one-shot between its deadline and the late ring.
        clock.now = at("2026-01-15T05:30")
        alarms.setEnabled(daily, false)
        runCurrent()
        clock.now = at("2026-01-15T06:05")
        alarms.setEnabled(once, false)
        runCurrent()
        assertTrue(alarmClocks().isEmpty())
        assertEquals(emptyMap<Long, Instant>(), sessions.current()?.acceptedLate)

        clock.now = at("2026-01-15T06:10")
        alarms.setEnabled(daily, true)
        alarms.setEnabled(once, true)
        runCurrent()
        confirmMissed()

        val tomorrow = at("2026-01-16T06:00")
        assertEquals(listOf(ScheduledRing(daily, tomorrow, tomorrow), ScheduledRing(once, tomorrow, tomorrow)), alarmClocks())
        assertTrue(notifier.missed.isEmpty())
        assertEquals(tomorrow, scheduler.plan.value.forAlarm(once)?.deadline)
    }

    @Test
    fun `an accepted alarm edited to another time rings at the new time`() = runTest {
        val scheduler = scheduler()
        val id = acceptedLate(sixDaily)

        // 06:15 is 25 minutes after 05:50 and within the late window, but nobody agreed to that.
        alarms.upsert(alarms.get(id)!!.copy(time = LocalTime.of(5, 50)))
        runCurrent()

        val deadline = at("2026-01-15T05:50")
        assertEquals(listOf(ScheduledRing(id, deadline, deadline)), alarmClocks())
        assertEquals(sixLate, scheduler.plan.value.forAlarm(id)?.late?.ringAt)
    }

    @Test
    fun `an accepted late option is set after the deadline and turning it down moves it back`() = runTest {
        val scheduler = scheduler()
        val id = acceptedLate(sixDaily)

        assertEquals(listOf(ScheduledRing(id, sixLate, sixDeadline)), alarmClocks())
        assertEquals(WakeExplanation.LateCycles(4, 15), scheduler.plan.value.forAlarm(id)?.explanation)

        sessions.revokeLate(id)
        runCurrent()

        assertEquals(listOf(ScheduledRing(id, sixDeadline, sixDeadline)), alarmClocks())
        assertEquals(sixLate, scheduler.plan.value.forAlarm(id)?.late?.ringAt)
    }

    @Test
    fun `every reschedule between the deadline and the late ring keeps the late ring`() = runTest {
        val scheduler = scheduler()
        val id = acceptedLate(sixDaily)
        val other = alarms.upsert(sevenDaily.copy(time = LocalTime.of(6, 5)))
        runCurrent()
        val late = ScheduledRing(id, sixLate, sixDeadline)

        clock.now = at("2026-01-15T06:00:30")
        scheduler.rescheduleAll() // clock change
        assertTrue(late in alarmClocks())

        settings.update { it.copy(headphonesOnly = true) } // a setting that leaves the late option alone
        runCurrent()
        assertTrue(late in alarmClocks())

        clock.now = at("2026-01-15T06:05:01")
        ringState.markFired(other, at("2026-01-15T06:05")) // the other alarm fired
        scheduler.rescheduleAll()
        assertTrue(late in alarmClocks())

        clock.now = at("2026-01-15T06:10")
        val restarted = scheduler() // a process start or a reboot: a new scheduler, the same storage
        confirmMissed()

        assertEquals(listOf(late), alarmClocks().filter { it.alarmId == id })
        assertEquals(sixLate, restarted.plan.value.forAlarm(id)?.ringAt)
        assertEquals(sixLate, scheduler.plan.value.forAlarm(id)?.ringAt)
        assertTrue(notifier.missed.isEmpty())
    }

    @Test
    fun `a late ring is kept by the session alone when the persisted rings were lost`() = runTest {
        val scheduler = scheduler()
        val id = acceptedLate(sixOnce)

        clock.now = at("2026-01-15T06:05")
        ringState.setScheduled(emptyList())
        scheduler.rescheduleAll()

        assertEquals(listOf(ScheduledRing(id, sixLate, sixDeadline)), alarmClocks())
        assertEquals(true, alarms.get(id)?.enabled)
    }

    @Test
    fun `a late ring that fired moves the alarm to its next occurrence`() = runTest {
        val scheduler = scheduler()
        val id = acceptedLate(sixDaily)

        clock.now = sixLate.plusSeconds(1)
        ringState.markFired(id, sixDeadline)
        scheduler.rescheduleAll()
        confirmMissed()

        val tomorrow = at("2026-01-16T06:00")
        assertEquals(listOf(ScheduledRing(id, tomorrow, tomorrow)), alarmClocks())
        assertTrue(notifier.missed.isEmpty())
    }

    @Test
    fun `a late ring that never fires is reported 30 minutes after its ring time, not its deadline`() = runTest {
        val scheduler = scheduler()
        val id = acceptedLate(sixOnce)

        clock.now = at("2026-01-15T06:10")
        scheduler.rescheduleAll()
        confirmMissed()
        assertTrue(notifier.missed.isEmpty())

        clock.now = at("2026-01-15T06:50")
        scheduler.rescheduleAll()
        confirmMissed()

        assertEquals(listOf(MissedAlarm(id, "train", sixDeadline, MissedReason.NOT_FIRED)), notifier.missed)
        assertEquals(false, alarms.get(id)?.enabled)
    }

    @Test
    fun `turning a late option down after the deadline rings at once`() = runTest {
        val scheduler = scheduler()
        val id = acceptedLate(sixDaily)
        clock.now = at("2026-01-15T06:05")
        scheduler.rescheduleAll()

        sessions.revokeLate(id)
        runCurrent()

        assertEquals(listOf(ScheduledRing(id, clock.now, sixDeadline)), alarmClocks())
        assertEquals(
            WakeExplanation.AtDeadline(DeadlineReason.NO_CYCLE_IN_WINDOW),
            scheduler.plan.value.forAlarm(id)?.explanation,
        )
    }

    @Test
    fun `ending the session after the deadline rings a late ring at once`() = runTest {
        val scheduler = scheduler()
        val id = acceptedLate(sixDaily)
        clock.now = at("2026-01-15T06:05")
        scheduler.rescheduleAll()

        sessions.end()
        runCurrent()

        assertEquals(listOf(ScheduledRing(id, clock.now, sixDeadline)), alarmClocks())
        assertEquals(WakeExplanation.AtDeadline(DeadlineReason.NO_SESSION), scheduler.plan.value.forAlarm(id)?.explanation)
    }

    @Test
    fun `a session with an accepted late option is not ended before its last late ring`() = runTest {
        // 60 minute cycles from 14:25: 05:25 is 35 minutes early for 06:00, so 06:25 is the late option.
        // The session ends its 16 hours at 06:20.
        settings.update { it.copy(cycleMinutes = 60, fallAsleepMinutes = 5) }
        clock.now = at("2026-01-14T14:20")
        val scheduler = scheduler()
        val id = alarms.upsert(sixDaily)
        sessions.start(clock.instant())
        sessions.acceptLate(id, sixDeadline)
        runCurrent()
        val late = ScheduledRing(id, at("2026-01-15T06:25"), sixDeadline)
        assertEquals(listOf(late), alarmClocks())

        clock.now = at("2026-01-15T06:22")
        scheduler.rescheduleAll()

        assertEquals(mapOf(id to sixDeadline), sessions.current()?.acceptedLate)
        assertEquals(listOf(late), alarmClocks())
    }
}

