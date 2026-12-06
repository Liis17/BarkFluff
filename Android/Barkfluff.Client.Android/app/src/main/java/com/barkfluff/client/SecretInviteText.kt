package com.barkfluff.client

import android.content.Context

/** Текст входящего секретного приглашения в списке чатов. */
internal object SecretInviteText {

    /** Приветствие для строки: без переводов строк и лишних пробелов; null, если приветствия нет. */
    fun greetingArgument(greeting: String): String? =
        greeting.trim().replace(Regex("\\s+"), " ").takeIf { it.isNotEmpty() }

    /** «{имя} хочет начать с вами секретный чат» или с приветствием в кавычках. */
    fun incomingLine(context: Context, name: String, greeting: String): String {
        val argument = greetingArgument(greeting)
        return if (argument == null) {
            context.getString(R.string.secret_invite_incoming_plain, name)
        } else {
            context.getString(R.string.secret_invite_incoming_greeting, name, argument)
        }
    }
}
