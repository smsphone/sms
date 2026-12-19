package app.phoneapps.sms.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import app.phoneapps.sms.BuildConfig
import app.phoneapps.sms.demo.Demo
import app.phoneapps.sms.smart.NumberInfo
import app.phoneapps.sms.smart.Senders
import java.util.concurrent.ConcurrentHashMap

data class ContactHit(val name: String, val number: String, val label: String)

/** Имя контакта по адресу. hidden — скрытый контакт «Телефона» (в книге телефона его нет). */
data class ContactName(val name: String, val hidden: Boolean)

class ContactsCache(private val ctx: Context) {
    private val cache = ConcurrentHashMap<String, String>() // "" = нет контакта

    fun granted() = BuildConfig.DEMO || ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    fun clear() = cache.clear()

    fun name(address: String): String? = lookup(address)?.name

    /**
     * Сначала книга телефона, затем скрытые контакты «Телефона» (через его провайдер; там свой LruCache).
     * Скрытые здесь не кешируются, чтобы правки в «Телефоне» были видны сразу после его сигнала.
     */
    fun lookup(address: String): ContactName? {
        if (address.isBlank()) return null
        // Демо-сборка: только вымышленные контакты, книга телефона и «Телефон» не спрашиваются.
        if (BuildConfig.DEMO) return Demo.contact(address)
        systemName(address)?.let { return ContactName(it, false) }
        if (Senders.kind(address) != Senders.Kind.PHONE) return null
        return NumberInfo.hiddenContactName(ctx, address)?.let { ContactName(it, true) }
    }

    private fun systemName(address: String): String? {
        if (!granted()) return null
        val v = cache.getOrPut(address) {
            runCatching {
                val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
                ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull() ?: ""
        }
        return v.ifEmpty { null }
    }

    /** Поиск получателя: контакты телефона и скрытые контакты «Телефона». */
    fun search(query: String, limit: Int = 200): List<ContactHit> {
        if (BuildConfig.DEMO) return Demo.search(query, limit)
        val out = ArrayList<ContactHit>()
        val seen = HashSet<String>()
        if (granted()) {
            val uri = if (query.isBlank()) ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            else Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(query))
            runCatching {
                ctx.contentResolver.query(
                    uri,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER,
                        ContactsContract.CommonDataKinds.Phone.TYPE,
                        ContactsContract.CommonDataKinds.Phone.LABEL,
                    ),
                    null, null, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE LOCALIZED ASC",
                )?.use { c ->
                    while (c.moveToNext() && out.size < limit) {
                        val name = c.getString(0) ?: continue
                        val num = c.getString(1) ?: continue
                        val key = name + "|" + num.filter { it.isDigit() }.takeLast(10)
                        if (!seen.add(key)) continue
                        val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(ctx.resources, c.getInt(2), c.getString(3)).toString()
                        out += ContactHit(name, num, label)
                    }
                }
            }
        }
        // Скрытые контакты: тот же поиск по имени или цифрам номера.
        val q = query.trim().lowercase()
        val qd = q.filter { it.isDigit() }
        val hidden = NumberInfo.hiddenContacts(ctx).filter { h ->
            q.isEmpty() || h.name.lowercase().contains(q) || (qd.isNotEmpty() && h.number.filter { it.isDigit() }.contains(qd))
        }
        if (hidden.isEmpty()) return out
        for (h in hidden) {
            if (out.size >= limit) break
            val key = h.name + "|" + h.number.filter { it.isDigit() }.takeLast(10)
            if (seen.add(key)) out += ContactHit(h.name, h.number, h.label)
        }
        val collator = java.text.Collator.getInstance(java.util.Locale("ru"))
        return out.sortedWith { a, b -> collator.compare(a.name, b.name) }
    }
}
