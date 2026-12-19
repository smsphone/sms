package app.phoneapps.sms.smart

import android.content.Context
import org.json.JSONObject

/**
 * Общий справочник известных организаций (госуслуги, операторы, магазины, доставка…) — только чтобы
 * показать название и логотип. Не банк и не «проверено»: буквенное имя можно подделать.
 * Список одинаковый для всех и ничего не говорит о том, чем пользуется владелец телефона.
 */
/**
 * phones — номера службы с её сайта. У служб доставки банковских карт (category = card_delivery) сюда
 * же входят номера других известных служб доставки: банки отдают карты разным партнёрам, а поддержка в SMS
 * бывает общей.
 */
data class Org(val name: String, val domain: String, val category: String, val logo: String?, val phones: List<String> = emptyList()) {
    /** Курьерская служба, которая по поручению банков привозит карты и проверяет паспорт. Сама она не банк. */
    val cardDelivery get() = category == CARD_DELIVERY
    companion object { const val CARD_DELIVERY = "card_delivery" }
}

object Orgs {
    @Volatile private var map: Map<String, Org>? = null
    private lateinit var app: Context

    fun init(ctx: Context) { app = ctx.applicationContext }

    private fun key(s: String) = s.trim().lowercase().filter { it.isLetterOrDigit() }

    private fun load(): Map<String, Org> = map ?: synchronized(this) {
        map ?: runCatching {
            val root = JSONObject(app.assets.open("orgs.json").bufferedReader().use { it.readText() })
            val arr = root.getJSONArray("orgs")
            fun phones(o: JSONObject) = o.optJSONArray("phones")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
            val courierPhones = (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optString("category") == Org.CARD_DELIVERY }.flatMap(::phones).distinct()
            buildMap {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val cat = o.optString("category")
                    val org = Org(o.getString("name"), o.optString("domain"), cat, if (o.isNull("logo")) null else o.optString("logo").ifBlank { null },
                        if (cat == Org.CARD_DELIVERY) courierPhones else phones(o))
                    val s = o.optJSONArray("senders") ?: continue
                    for (j in 0 until s.length()) key(s.getString(j)).takeIf { it.length >= 2 }?.let { putIfAbsent(it, org) }
                }
            }
        }.getOrDefault(emptyMap()).also { map = it }
    }

    /** Только буквенные имена отправителей: номер телефона организации по справочнику не определяем. */
    fun match(address: String, kind: Senders.Kind): Org? = if (kind != Senders.Kind.ALPHA) null else find(load(), address)

    /**
     * Точное имя, затем части имени («DIT_EMIAS» → «EMIAS»), затем известное имя в начале
     * («BeelineWiFi» → «Beeline», не короче 5 знаков, чтобы «MTS» не ловил «MTSBank»).
     * Банки проверяются раньше и сюда не доходят.
     */
    internal fun <T> find(map: Map<String, T>, address: String): T? {
        map[key(address)]?.let { return it }
        val parts = address.split('_', '-', '.', ' ', '/').map(::key)
        if (parts.size > 1) for (p in parts) if (p.length >= 4) map[p]?.let { return it }
        val k = key(address)
        return map.entries.filter { it.key.length >= 5 && k.startsWith(it.key) }.maxByOrNull { it.key.length }?.value
    }
}
