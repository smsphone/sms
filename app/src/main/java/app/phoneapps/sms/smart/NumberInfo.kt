package app.phoneapps.sms.smart

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.util.LruCache
import app.phoneapps.sms.BuildConfig
import app.phoneapps.sms.demo.Demo

/**
 * Название, вывод по базам и оператор для номера-отправителя — у приложения «Телефон»: там офлайн-базы
 * и имена из Telegram. Сообщения сами в сеть не ходят. Нет «Телефона» — просто null.
 * Скрытый контакт «Телефона» (его нет в книге телефона) приходит с nameSource = "hidden_contact" и level = "CONTACT".
 */
data class NumberNote(val name: String?, val nameSource: String?, val level: String?, val note: String?) {
    /** Скрытый контакт звонилки: для «Сообщений» это такой же контакт, как из книги. */
    val isHiddenContact get() = nameSource == NumberInfo.SOURCE_HIDDEN && !name.isNullOrBlank()
}

/** Номер скрытого контакта (для поиска при новом сообщении). */
data class HiddenContactNumber(val name: String, val number: String, val label: String)

object NumberInfo {
    private const val PKG = "app.phoneapps.calls"
    private const val PERM = "app.phoneapps.calls.permission.NUMBER_INFO"
    private const val AUTHORITY = "app.phoneapps.calls.numberinfo"
    private val URI = Uri.parse("content://$AUTHORITY/number")
    private val CONTACTS_URI = Uri.parse("content://$AUTHORITY/hidden_contacts")
    /** «Телефон» сообщает сюда (notifyChange), что скрытые контакты изменились. */
    val CHANGES_URI: Uri get() = URI
    const val SOURCE_HIDDEN = "hidden_contact"
    const val LEVEL_CONTACT = "CONTACT"
    private val cache = LruCache<String, Pair<Long, NumberNote?>>(512)
    private const val TTL = 10 * 60_000L

    /** «Телефон» установлен, его провайдер настоящий (тот же ключ подписи), и у нас есть разрешение. */
    fun available(ctx: Context) = ctx.checkSelfPermission(PERM) == PackageManager.PERMISSION_GRANTED &&
        app.phoneapps.sms.data.Peer.trustedProvider(ctx, AUTHORITY, PKG)

    /** Только для номеров (не буквенных имён). Вызывать не из главного потока. */
    fun get(ctx: Context, address: String): NumberNote? {
        // Демо-сборка: ответ «Телефона» для вымышленных номеров, к настоящему «Телефону» не обращаемся.
        if (BuildConfig.DEMO) return Demo.numberNote(address)
        var d = address.filter(Char::isDigit)
        if (d.length == 11 && d.startsWith("8")) d = "7" + d.drop(1)
        if (d.length == 10 && d.startsWith("9")) d = "7$d"
        if (d.length < 11) return null
        cache.get(d)?.let { (t, v) -> if (System.currentTimeMillis() - t < TTL) return v }
        if (!available(ctx)) return null
        val v = runCatching {
            ctx.contentResolver.query(URI.buildUpon().appendPath(d).build(), null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) null else {
                    fun s(k: String) = c.getColumnIndex(k).takeIf { it >= 0 }?.let { c.getString(it) }?.takeIf { it.isNotBlank() }
                    NumberNote(s("name"), s("name_source"), s("level"), s("note"))
                }
            }
        }.getOrNull()
        cache.put(d, System.currentTimeMillis() to v)
        return v
    }

    /** Имя скрытого контакта «Телефона» по номеру или null. Тот же кеш (LruCache), поэтому годится и для уведомлений в фоне. */
    fun hiddenContactName(ctx: Context, address: String): String? = get(ctx, address)?.takeIf { it.isHiddenContact }?.name

    /** Все номера скрытых контактов «Телефона» (для поиска получателя). Вызывать не из главного потока. */
    fun hiddenContacts(ctx: Context): List<HiddenContactNumber> {
        if (BuildConfig.DEMO) return Demo.hiddenContacts()
        if (!available(ctx)) return emptyList()
        return runCatching {
            ctx.contentResolver.query(CONTACTS_URI, null, null, null, null)?.use { c ->
                val iName = c.getColumnIndex("name"); val iNum = c.getColumnIndex("number"); val iLabel = c.getColumnIndex("label")
                if (iName < 0 || iNum < 0) return@use emptyList()
                buildList {
                    while (c.moveToNext()) {
                        val name = c.getString(iName) ?: continue
                        val num = c.getString(iNum) ?: continue
                        add(HiddenContactNumber(name, num, if (iLabel >= 0) c.getString(iLabel).orEmpty() else ""))
                    }
                }
            }
        }.getOrNull().orEmpty()
    }

    fun clear() = cache.evictAll()
}
