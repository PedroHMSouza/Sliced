package com.pedrohmsouza.sliced.data

import com.pedrohmsouza.sliced.SampleData
import com.pedrohmsouza.sliced.domain.WorkoutRules
import com.pedrohmsouza.sliced.domain.WorkoutRules.updateSet
import com.pedrohmsouza.sliced.model.Draft
import com.pedrohmsouza.sliced.model.DraftSet
import com.pedrohmsouza.sliced.model.FieldKey
import com.pedrohmsouza.sliced.model.StaticProgram
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Treino esquecido aberto: depois de 12 h ele fecha sozinho com 3 h de duração. */
@OptIn(ExperimentalCoroutinesApi::class)
class ActiveWorkoutTest {
    private val hour = 60 * 60_000L

    private class Env(scope: TestScope, initial: Draft?) {
        val sessions = InMemorySessionRepository()
        val drafts = InMemoryDraftRepository(initial)
        val finished = mutableListOf<ActiveWorkout.AutoFinished>()
        // O relógio do app acompanha o tempo virtual do teste.
        val active = ActiveWorkout(drafts, sessions, flowOf(StaticProgram), { scope.testScheduler.currentTime }, scope.backgroundScope)
        init { scope.backgroundScope.launch { active.autoFinished.collect { finished += it } } }
    }

    private fun draftWithOneSetDone(startedAt: Long): Draft =
        WorkoutRules.newDraft(StaticProgram.treino("B")!!, emptyList(), startedAt)
            .updateSet(0, 0) { DraftSet(mapOf(FieldKey.KG to "100", FieldKey.REPS to "12"), done = true) }

    @Test fun openWorkoutIsFinishedAfter12hWith3hDuration() = runTest {
        val env = Env(this, draftWithOneSetDone(startedAt = 0L))
        runCurrent()
        assertNotNull(env.active.draft.value)

        advanceTimeBy(12 * hour - 1_000); runCurrent()
        assertNotNull("ainda não deu 12 h", env.active.draft.value)

        advanceTimeBy(2_000); runCurrent()
        assertNull(env.active.draft.value)
        assertNull(env.drafts.draft.first())
        val s = env.sessions.sessions.first().single()
        assertEquals("B", s.treino)
        assertEquals(180, s.durationMin)
        assertEquals(3 * hour, s.finishedAt - s.startedAt)
        assertEquals(1, s.exercises.single().sets.size)
        assertEquals("B", env.finished.single().treino)
    }

    @Test fun workoutAlreadyExpiredWhenAppOpensIsClosedBeforeLoading() = runTest {
        advanceTimeBy(30 * hour) // app aberto no dia seguinte
        val env = Env(this, draftWithOneSetDone(startedAt = 0L))
        runCurrent()
        assertTrue(env.active.loaded.value)
        assertNull("o app já abre sem treino em andamento", env.active.draft.value)
        assertEquals(180, env.sessions.sessions.first().single().durationMin)
    }

    @Test fun expiredWorkoutWithoutCheckedSetsIsDiscarded() = runTest {
        val env = Env(this, WorkoutRules.newDraft(StaticProgram.treino("A")!!, SampleData.history, 0L))
        runCurrent()
        advanceTimeBy(12 * hour + 1); runCurrent()
        assertNull(env.active.draft.value)
        assertTrue(env.sessions.sessions.first().isEmpty())
        assertNull(env.finished.single().session)
    }

    @Test fun finishedManuallyBefore12hNothingHappensLater() = runTest {
        val env = Env(this, draftWithOneSetDone(startedAt = 0L))
        runCurrent()
        env.active.clear()
        advanceTimeBy(13 * hour); runCurrent()
        assertTrue(env.sessions.sessions.first().isEmpty())
        assertTrue(env.finished.isEmpty())
    }

    @Test fun newWorkoutStartedLaterGetsItsOwn12h() = runTest {
        val env = Env(this, null)
        runCurrent()
        advanceTimeBy(5 * hour)
        env.active.start { draftWithOneSetDone(startedAt = testScheduler.currentTime) }
        advanceTimeBy(11 * hour); runCurrent()
        assertNotNull("só 11 h desde o início", env.active.draft.value)
        advanceTimeBy(2 * hour); runCurrent()
        assertNull(env.active.draft.value)
    }

    @Test fun startDoesNothingWhenAWorkoutIsOpen() = runTest {
        val env = Env(this, draftWithOneSetDone(startedAt = 0L))
        runCurrent()
        val before = env.active.draft.value
        assertEquals(false, env.active.start { WorkoutRules.newDraft(StaticProgram.treino("C")!!, emptyList(), 1L) })
        assertEquals(before, env.active.draft.value)
    }
}
