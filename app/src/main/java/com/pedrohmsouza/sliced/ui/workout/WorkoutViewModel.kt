package com.pedrohmsouza.sliced.ui.workout

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.pedrohmsouza.sliced.R
import com.pedrohmsouza.sliced.data.ActiveWorkout
import com.pedrohmsouza.sliced.data.SessionRepository
import com.pedrohmsouza.sliced.domain.Fmt
import com.pedrohmsouza.sliced.domain.WorkoutRules
import com.pedrohmsouza.sliced.domain.WorkoutRules.updateExercise
import com.pedrohmsouza.sliced.domain.WorkoutRules.updateSet
import com.pedrohmsouza.sliced.model.Draft
import com.pedrohmsouza.sliced.model.DraftSet
import com.pedrohmsouza.sliced.model.FieldKey
import com.pedrohmsouza.sliced.model.LoggedSet
import com.pedrohmsouza.sliced.model.PlannedExercise
import com.pedrohmsouza.sliced.model.ProgramSource
import com.pedrohmsouza.sliced.model.Session
import com.pedrohmsouza.sliced.model.Treino
import com.pedrohmsouza.sliced.ui.UserMessages
import com.pedrohmsouza.sliced.ui.container
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Dados de um exercício para a tela: o plano da ficha + o que foi feito da última vez. */
data class ExerciseUi(
    val planned: PlannedExercise?,
    val previous: List<LoggedSet>,
    val canIncrease: Boolean,
)

data class WorkoutUiState(
    val loading: Boolean = true,
    val draft: Draft? = null,
    val treino: Treino? = null,
    val exercises: List<ExerciseUi> = emptyList(),
    val progress: WorkoutRules.Progress = WorkoutRules.Progress(0, 0, 0.0),
    val showFinish: Boolean = false,
    val saving: Boolean = false,
    /** O treino acabou de ser salvo/descartado (a navegação vem pelo evento, não pelo "sem rascunho"). */
    val closed: Boolean = false,
)

sealed interface WorkoutEvent {
    /** Série sem nenhum valor: a tela foca o primeiro campo vazio. */
    data class FocusField(val exerciseIndex: Int, val setIndex: Int, val key: FieldKey) : WorkoutEvent
    data class Saved(val sessionId: String) : WorkoutEvent
    data object Closed : WorkoutEvent
}

/** Controle do timer de descanso (implementado por RestTimer). Interface = fácil de testar. */
interface RestControl {
    fun start(seconds: Int, label: String)
    fun stop()
}

class WorkoutViewModel(
    programs: Flow<ProgramSource>,
    private val sessionRepo: SessionRepository,
    /** Dono do treino em andamento (vive o app inteiro; ver [ActiveWorkout]). */
    private val active: ActiveWorkout,
    private val messages: UserMessages,
    private val rest: RestControl,
    private val now: () -> Long,
) : ViewModel() {

    private val draft: StateFlow<Draft?> = active.draft
    private data class Flags(val sheet: Boolean = false, val saving: Boolean = false, val closed: Boolean = false)
    private val flags = MutableStateFlow(Flags())

    private val sessions: StateFlow<List<Session>> =
        sessionRepo.sessions.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Ficha atual (null até a primeira leitura). Se for editada durante o treino, o rascunho não muda. */
    private val program: StateFlow<ProgramSource?> = programs.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val events = Channel<WorkoutEvent>(Channel.BUFFERED)
    val eventFlow: Flow<WorkoutEvent> = events.receiveAsFlow()

    val uiState: StateFlow<WorkoutUiState> = combine(draft, sessions, active.loaded, flags, program) { d, s, isLoaded, f, p ->
        if (d == null || p == null) return@combine WorkoutUiState(loading = !isLoaded || p == null, closed = f.closed)
        WorkoutUiState(
            loading = false,
            draft = d,
            treino = p.treino(d.treino),
            exercises = d.exercises.map { e ->
                val planned = p.exercise(e.exerciseId)
                ExerciseUi(
                    planned = planned,
                    previous = WorkoutRules.previousSets(s, e.exerciseId).orEmpty(),
                    canIncrease = planned != null && WorkoutRules.canIncrease(planned, s),
                )
            },
            progress = WorkoutRules.progress(d),
            showFinish = f.sheet,
            saving = f.saving,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WorkoutUiState())

    private fun edit(transform: (Draft) -> Draft) = active.edit(transform)

    fun onFieldChange(exerciseIndex: Int, setIndex: Int, key: FieldKey, raw: String) {
        val clean = Fmt.sanitize(raw, key)
        edit { it.updateSet(exerciseIndex, setIndex) { s -> s.copy(values = s.values + (key to clean)) } }
    }

    fun onNoteChange(exerciseIndex: Int, text: String) =
        edit { it.updateExercise(exerciseIndex) { e -> e.copy(note = text.take(200)) } }

    fun onToggleSet(exerciseIndex: Int, setIndex: Int) {
        val d = draft.value ?: return
        val p = program.value ?: return
        when (val r = WorkoutRules.toggleSet(d, exerciseIndex, setIndex, sessions.value, p)) {
            is WorkoutRules.ToggleResult.Missing -> {
                messages.show(R.string.msg_fill_fields, r.fields.joinToString(" e ") { it.label })
                events.trySend(WorkoutEvent.FocusField(exerciseIndex, setIndex, r.fields.first()))
            }
            is WorkoutRules.ToggleResult.Updated -> {
                edit { r.draft }
                if (r.restSec > 0) rest.start(r.restSec, r.exerciseName)
            }
        }
    }

    fun onAddSet(exerciseIndex: Int) = edit { it.updateExercise(exerciseIndex) { e -> e.copy(sets = e.sets + DraftSet()) } }

    fun onRemoveSet(exerciseIndex: Int) = edit {
        it.updateExercise(exerciseIndex) { e -> if (e.sets.size > 1) e.copy(sets = e.sets.dropLast(1)) else e }
    }

    fun onStartRest(exerciseIndex: Int) {
        val e = draft.value?.exercises?.getOrNull(exerciseIndex) ?: return
        val sec = program.value?.exercise(e.exerciseId)?.restSec ?: 0
        if (sec > 0) rest.start(sec, e.name)
    }

    fun onOpenFinish() = flags.update { it.copy(sheet = true) }
    fun onCloseFinish() = flags.update { it.copy(sheet = false) }

    /** Salva no histórico; só depois apaga o rascunho (nada se perde se der erro). */
    fun onSave() {
        val d = draft.value ?: return
        val p = program.value ?: return
        if (flags.value.saving || WorkoutRules.progress(d).done == 0) return
        flags.update { it.copy(saving = true) }
        viewModelScope.launch {
            val session = WorkoutRules.buildSession(d, now(), p)
            val ok = runCatching { sessionRepo.save(session) }.isSuccess
            flags.update { it.copy(saving = false) }
            if (!ok) {
                messages.show(R.string.msg_save_failed)
                return@launch
            }
            closeDraft()
            messages.show(R.string.msg_saved, session.treino, session.durationMin)
            events.trySend(WorkoutEvent.Saved(session.id))
        }
    }

    fun onDiscard() {
        closeDraft()
        messages.show(R.string.msg_discarded)
        events.trySend(WorkoutEvent.Closed)
    }

    private fun closeDraft() {
        flags.value = Flags(closed = true)
        active.clear()
        rest.stop()
    }

    companion object {
        fun factory(rest: RestControl) = viewModelFactory {
            initializer {
                val c = this.container
                WorkoutViewModel(c.programs.program, c.sessions, c.activeWorkout, c.messages, rest, c.now)
            }
        }
    }
}
