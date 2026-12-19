package app.phoneapps.sms.pc

import android.content.Context
import android.net.Uri
import app.phoneapps.sms.data.Peer

/**
 * «Позвонить с ПК»: звонит «Телефон» (у «Сообщений» нет права звонить), через свой провайдер
 * content://app.phoneapps.calls.dial, метод "call", arg = номер → {ok, error}. Подпись провайдера проверяется до вызова.
 */
object Dialer {
    private const val AUTHORITY = "app.phoneapps.calls.dial"
    private val NUMBER = Regex("^\\+?[0-9]{3,15}$")

    /** Номер для звонка с ПК: без пробелов, скобок и дефисов ровно `^\+?[0-9]{3,15}$`, иначе null (USSD и MMI — нет). */
    fun dialable(raw: String?): String? = raw?.replace(Regex("[\\s()\\-]"), "")?.takeIf { NUMBER.matches(it) }

    /** null — звонок начат, иначе текст ошибки для страницы. */
    fun call(ctx: Context, raw: String): String? {
        val number = dialable(raw) ?: return "Это не номер телефона"
        if (!Peer.trustedProvider(ctx, AUTHORITY)) return "«Телефон» не установлен, старой версии или подписан другим ключом"
        val r = runCatching { ctx.contentResolver.call(Uri.parse("content://$AUTHORITY"), "call", number, null) }
            .getOrElse { return "«Телефон» не ответил: " + (it.message ?: it.javaClass.simpleName) }
            ?: return "«Телефон» не ответил"
        return if (r.getBoolean("ok")) null else r.getString("error") ?: "ошибка"
    }
}
