package app.phoneapps.sms.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Process

/**
 * «Телефон» — второе приложение проекта: тот же ключ подписи, общее разрешение NUMBER_INFO (signature).
 * Связь только через провайдеры, и с обеих сторон проверяется подпись:
 * - входящий вызов провайдера — звонящий подписан тем же ключом (callerTrusted);
 * - исходящий — провайдер принадлежит ожидаемому пакету с той же подписью (trustedProvider), иначе молча пропускаем.
 */
object Peer {
    const val CALLS_PKG = "app.phoneapps.calls"

    /** Вызов провайдера пришёл от приложения с нашей подписью (или от нас самих). */
    fun callerTrusted(ctx: Context): Boolean =
        ctx.packageManager.checkSignatures(Process.myUid(), Binder.getCallingUid()) == PackageManager.SIGNATURE_MATCH

    /** Провайдер с этим authority есть, он из пакета pkg, и pkg подписан тем же ключом. */
    fun trustedProvider(ctx: Context, authority: String, pkg: String = CALLS_PKG): Boolean {
        val pm = ctx.packageManager
        val info = runCatching { pm.resolveContentProvider(authority, 0) }.getOrNull() ?: return false
        return info.packageName == pkg && pm.checkSignatures(ctx.packageName, pkg) == PackageManager.SIGNATURE_MATCH
    }
}
