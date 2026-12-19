package app.phoneapps.sms.smart

import android.content.Context
import org.json.JSONObject

/**
 * Реестр имён отправителей банков (assets/bank_senders.json) и официальных номеров (assets/bank_official.json).
 * Совпадение имени — это «известный отправитель банка», а не криптографическое доказательство:
 * у SMS нет проверки отправителя, имя можно подделать. Поэтому вместе с меткой всегда проверяется текст.
 */
class BankRegistry(sendersJson: String, officialJson: String) {
    constructor(ctx: Context) : this(asset(ctx, "bank_senders.json"), asset(ctx, "bank_official.json"))

    companion object {
        private fun asset(ctx: Context, name: String) = ctx.assets.open(name).bufferedReader().use { it.readText() }
    }

    private val byKey = HashMap<String, MutableList<String>>()
    private val bySkeleton = HashMap<String, String>()
    private val official = HashMap<String, Official>()
    val snapshot: String
    val bankCount: Int
    val senderCount: Int

    init {
        val o = JSONObject(sendersJson)
        snapshot = o.optString("snapshot")
        val arr = o.getJSONArray("banks")
        var n = 0
        for (i in 0 until arr.length()) {
            val b = arr.getJSONObject(i)
            val name = b.getString("name")
            val ss = b.getJSONArray("senders")
            for (j in 0 until ss.length()) {
                val k = Senders.key(ss.getString(j))
                if (k.isEmpty()) continue
                val list = byKey.getOrPut(k) { ArrayList() }
                if (name !in list) list += name
                n++
            }
        }
        bankCount = arr.length(); senderCount = n
        for (k in byKey.keys) bySkeleton.putIfAbsent(Senders.skeleton(k), k)

        val off = JSONObject(officialJson).getJSONArray("banks")
        for (i in 0 until off.length()) {
            val b = off.getJSONObject(i)
            fun list(f: String) = b.optJSONArray(f)?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
            val bank = b.getString("bank")
            official[bank] = Official(bank, list("short"), list("phones"), list("callsFrom"), b.optString("src"), list("domains"), b.optString("logo").ifBlank { null })
            // Короткие номера из справочника тоже считаются именами отправителей банка.
            for (s in list("short") + list("extraSenders")) byKey.getOrPut(Senders.key(s)) { ArrayList() }.let { if (bank !in it) it += bank }
        }
    }

    fun official(bank: String): Official? = official[bank]

    fun match(address: String, kind: Senders.Kind): BankMatch? {
        if (kind != Senders.Kind.ALPHA && kind != Senders.Kind.SHORT) return null
        // «+900» — не короткий номер 900, а международный вид: такого отправителя у банка нет (как в звонилке).
        if (plusShort(address, kind)) return null
        return byKey[Senders.key(address)]?.let { BankMatch(merge(it)) }
    }

    /**
     * Имя, похожее на банковское, но не совпадающее: «9OO», «SВERBANK» с русской В.
     * Только по «скелету» похожих символов: правило «одна буква отличается» давало ложные тревоги
     * на настоящих отправителях с похожими именами.
     */
    fun lookalike(address: String, kind: Senders.Kind): String? {
        if (kind != Senders.Kind.ALPHA && kind != Senders.Kind.SHORT) return null
        val k = Senders.key(address)
        if (k.isEmpty()) return null
        if (plusShort(address, kind)) return byKey[k]?.firstOrNull() // «+900» похож на 900
        if (byKey.containsKey(k)) return null
        bySkeleton[Senders.skeleton(k)]?.let { return byKey[it]?.firstOrNull() }
        return null
    }

    private fun plusShort(address: String, kind: Senders.Kind) = kind == Senders.Kind.SHORT && address.trim().startsWith("+")

    /** «Банк ВТБ» и «ВТБ Бизнес», «Райффайзенбанк» и «… Бизнес» — один банк: подразделения склеиваются. */
    private fun merge(names: List<String>): List<String> {
        fun canon(n: String) = n.replace("Бизнес", "").replace("Банк ", "").replace(" Банк", "").trim().lowercase()
        return names.sortedBy { it.contains("Бизнес") }.distinctBy(::canon)
    }

}
