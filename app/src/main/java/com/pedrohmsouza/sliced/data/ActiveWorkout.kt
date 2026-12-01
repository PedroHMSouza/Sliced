package com.pedrohmsouza.sliced.data

import com.pedrohmsouza.sliced.domain.WorkoutRules
import com.pedrohmsouza.sliced.model.Draft
import com.pedrohmsouza.sliced.model.ProgramSource
import com.pedrohmsouza.sliced.model.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * O treino em andamento, com um único dono para o app inteiro.
 *
 * Antes, cada tela de treino guardava a própria cópia do rascunho. Com o fechamento
 * automático (12 h), duas partes do app passaram a mexer no mesmo rascunho: a tela e o
 * "relógio" que fecha o treino esquecido. Se cada uma tivesse sua cópia, a tela poderia
 * regravar um treino que acabou de ser fechado. Aqui há uma cópia só, e tudo roda na
 * thread principal ([scope] usa `Dispatchers.Main`), então duas mudanças nunca se cruzam.
 *
 * Gravação: cada mudança entra numa fila CONFLATED (só o pedido mais recente importa) com
 * um único consumidor, que garante a ordem: um "salvar" antigo nunca sobrescreve um mais novo.
 */
class ActiveWorkout(
    private val draftRepo: DraftRepository,
    private val sessionRepo: SessionRepository,
    private val programs: Flow<ProgramSource>,
    private val now: () -> Long,
    private val scope: CoroutineScope,
) {
    private val _draft = MutableStateFlow<Draft?>(null)
    val draft: StateFlow<Draft?> = _draft

    private val _loaded = MutableStateFlow(false)
    /** false até a primeira leitura do banco terminar. */
    val loaded: StateFlow<Boolean> = _loaded

    /** Resultado de um fechamento automático: a sessão salva, ou null se foi descartado (nenhuma série marcada). */
    data class AutoFinished(val treino: String, val session: Session?)

    private val _autoFinished = MutableSharedFlow<AutoFinished>(extraBufferCapacity = 4)
    val autoFinished: SharedFlow<AutoFinished> = _autoFinished

    private sealed interface Write { data class Save(val d: Draft) : Write; data object Clear : Write }
    private val writes = Channel<Write>(Channel.CONFLATED)
    private var expiryJob: Job? = null

    init {
        scope.launch {
            for (w in writes) when (w) {
                is Write.Save -> draftRepo.save(w.d)
                Write.Clear -> draftRepo.clear()
            }
        }
        scope.launch {
            _draft.value = draftRepo.draft.first()
            // Antes de liberar o app: um treino de ontem já aparece fechado, não "em andamento".
            expireIfNeeded()
            _loaded.value = true
            armExpiry()
        }
    }

    /** Começa um treino, se não houver outro em andamento. Devolve false se já havia um. */
    suspend fun start(create: () -> Draft): Boolean {
        awaitLoaded()
        if (_draft.value != null) return false
        val d = create()
        _draft.value = d
        writes.trySend(Write.Save(d)) // pela fila: um "Clear" pendente nunca apaga o treino novo
        armExpiry()
        return true
    }

    /** Altera o treino em andamento (sem treino, não faz nada). */
    fun edit(transform: (Draft) -> Draft) {
        val current = _draft.value ?: return
        val next = transform(current).copy(updatedAt = now())
        _draft.value = next
        writes.trySend(Write.Save(next))
    }

    /** Encerra o treino em andamento (depois de salvo no histórico, ou descartado). */
    fun clear() {
        expiryJob?.cancel()
        _draft.value = null
        writes.trySend(Write.Clear)
    }

    /** Chamado quando o app volta para a tela: o relógio pode ter parado com o celular dormindo. */
    fun onAppForeground() {
        scope.launch { checkExpired() }
    }

    /** Se o treino passou de 12 h, fecha: salva as séries marcadas com 3 h de duração. */
    suspend fun checkExpired() {
        awaitLoaded()
        expireIfNeeded()
    }

    private suspend fun expireIfNeeded() {
        val d = _draft.value ?: return
        if (!WorkoutRules.isExpired(d, now())) return
        val session = WorkoutRules.autoFinishSession(d, programs.first())
        if (session != null) {
            // Se a gravação falhar, o rascunho fica e tentamos de novo na próxima vez.
            if (runCatching { sessionRepo.save(session) }.isFailure) return
        }
        if (_draft.value?.id != d.id) return // alguém já encerrou este treino enquanto salvávamos
        clear()
        _autoFinished.emit(AutoFinished(d.treino, session))
    }

    /** Agenda a verificação para o momento exato em que o treino completa 12 h. */
    private fun armExpiry() {
        expiryJob?.cancel()
        val d = _draft.value ?: return
        expiryJob = scope.launch {
            delay(max(0L, d.startedAt + WorkoutRules.AUTO_FINISH_AFTER_MS - now()))
            checkExpired()
        }
    }

    private suspend fun awaitLoaded() {
        if (!_loaded.value) _loaded.first { it }
    }
}
