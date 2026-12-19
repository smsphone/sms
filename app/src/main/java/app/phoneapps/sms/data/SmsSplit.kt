package app.phoneapps.sms.data

/**
 * Деление текста на части SMS без системного SmsManager.divideMessage.
 * На Pixel divideMessage для текста не в GSM-7 (кириллица) спрашивает у системы GID1 SIM-карты
 * и без READ_PHONE_STATE падает с SecurityException. Правила те же: GSM-7 — 160 знаков (в склейке 153),
 * знаки расширенной таблицы занимают два места (сам знак ESC в тексте — не GSM-7); иначе UCS-2 — 70 (в склейке 67), суррогатные пары не разрываются.
 */
object SmsSplit {
    private const val BASIC = "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"
    private const val EXT = "\u000C^{}\\[~]|€"

    private fun gsmCost(c: Char): Int = when { BASIC.indexOf(c) >= 0 -> 1; EXT.indexOf(c) >= 0 -> 2; else -> -1 }

    fun parts(text: String): ArrayList<String> {
        val gsm = text.all { gsmCost(it) > 0 }
        return if (gsm) cut(text, 160, 153) { gsmCost(it) } else cut(text, 70, 67) { 1 }
    }

    private inline fun cut(text: String, single: Int, multi: Int, cost: (Char) -> Int): ArrayList<String> {
        if (text.sumOf { cost(it) } <= single) return arrayListOf(text)
        val out = ArrayList<String>()
        var start = 0; var used = 0; var i = 0
        while (i < text.length) {
            val pair = Character.isHighSurrogate(text[i]) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1])
            val w = if (pair) 2 else cost(text[i])
            if (used + w > multi) { out += text.substring(start, i); start = i; used = 0 }
            used += w; i += if (pair) 2 else 1
        }
        if (start < text.length) out += text.substring(start)
        return out
    }
}
