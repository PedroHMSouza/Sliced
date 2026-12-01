package com.pedrohmsouza.sliced

import android.content.Context
import com.pedrohmsouza.sliced.timer.AndroidRestEffects
import com.pedrohmsouza.sliced.timer.RestTimer
import com.pedrohmsouza.sliced.ui.UserMessages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.pedrohmsouza.sliced.data.ActiveWorkout
import com.pedrohmsouza.sliced.data.DraftRepository
import com.pedrohmsouza.sliced.data.ExerciseMediaStore
import com.pedrohmsouza.sliced.data.MediaFiles
import com.pedrohmsouza.sliced.data.ProgramRepository
import com.pedrohmsouza.sliced.data.RoomDraftRepository
import com.pedrohmsouza.sliced.data.RoomProgramRepository
import com.pedrohmsouza.sliced.data.RoomSessionRepository
import com.pedrohmsouza.sliced.data.SessionRepository
import com.pedrohmsouza.sliced.data.db.AppDatabase

/**
 * Injeção de dependência manual.
 *
 * Por que não Hilt? O app tem um banco, três repositórios e um timer: dá para montar
 * tudo à mão neste arquivo, e fica explícito quem cria o quê e quanto tempo cada objeto
 * vive. O Hilt faz exatamente isso, só que gerando código por anotações — vale a pena
 * quando o grafo cresce (vários módulos, escopos por tela). Migrar depois é direto:
 * cada `val` daqui vira um `@Provides`.
 *
 * Uma única instância é criada em [SlicedApp] e vive enquanto o processo viver.
 */
class AppContainer(private val context: Context) {
    val now: () -> Long = System::currentTimeMillis
    // `by lazy`: o banco só é aberto na primeira vez em que alguém precisar dele.
    val database: AppDatabase by lazy { AppDatabase.create(context) }
    val sessions: SessionRepository by lazy { RoomSessionRepository(database.sessionDao()) }
    val drafts: DraftRepository by lazy { RoomDraftRepository(database.draftDao()) }
    val programs: ProgramRepository by lazy { RoomProgramRepository(database.programDao(), now) }
    val media: MediaFiles = ExerciseMediaStore(context)
    val messages = UserMessages()

    /** Escopo que vive o app inteiro: para gravações que não podem ser canceladas ao sair da tela. */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Treino em andamento: um dono só (tela de treino + fechamento automático de 12 h). */
    val activeWorkout: ActiveWorkout by lazy {
        ActiveWorkout(drafts, sessions, programs.program, now, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    }

    /** Timer de descanso: um só para o app todo (a barra e a notificação mostram o mesmo). */
    val restTimer: RestTimer by lazy {
        RestTimer(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            effects = AndroidRestEffects(context),
            prefs = context.getSharedPreferences("rest_timer", Context.MODE_PRIVATE),
            now = now,
        )
    }
}
