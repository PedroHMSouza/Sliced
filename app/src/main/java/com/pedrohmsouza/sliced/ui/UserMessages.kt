package com.pedrohmsouza.sliced.ui

import androidx.annotation.StringRes
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Avisos rápidos (snackbar) que precisam sobreviver à troca de tela — por exemplo,
 * "Treino A salvo" aparece já no Histórico. O ViewModel não tem acesso aos textos do app
 * (`Context`), então manda o id do recurso e os argumentos; a UI monta o texto.
 */
data class UiMessage(@StringRes val res: Int, val args: List<Any> = emptyList())

class UserMessages {
    // Channel (e não SharedFlow): um aviso dado antes de a tela existir (ex.: ao abrir o app,
    // "treino fechado sozinho") fica guardado até a tela começar a ouvir, em vez de se perder.
    private val channel = Channel<UiMessage>(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: Flow<UiMessage> = channel.receiveAsFlow()
    fun show(@StringRes res: Int, vararg args: Any) { channel.trySend(UiMessage(res, args.toList())) }
}
