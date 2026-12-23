package app.phoneapps.sms.data

import android.provider.Telephony.Sms
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Verdict

/**
 * Сообщение для экранов. id — ключ сообщения в приложении: у SMS это _id в content://sms, у MMS — минус _id
 * в content://mms (у SMS и MMS свои счётчики, поэтому знак разводит их в отметках «спам», ключах списков и удалении).
 * body — текст: у SMS весь, у MMS тема и текстовые части (по нему работают классификатор, поиск и уведомления).
 */
data class Msg(
    val id: Long,
    val threadId: Long,
    val address: String,
    val body: String,
    val date: Long,
    val type: Int,
    val read: Boolean,
    val subId: Int,
    /** Только у MMS: вложения, участники, состояние загрузки. Ящики MMS (msg_box 1–5) совпадают с типами SMS. */
    val mms: MmsInfo? = null,
) {
    val incoming get() = type == Sms.MESSAGE_TYPE_INBOX
    val failed get() = type == Sms.MESSAGE_TYPE_FAILED
    val pending get() = type == Sms.MESSAGE_TYPE_OUTBOX || type == Sms.MESSAGE_TYPE_QUEUED
    val isMms get() = mms != null

    /** Строка для списка диалогов и уведомлений: у MMS с вложением — «Фото», «Фото: текст» и т. п. */
    val preview: String get() {
        val m = mms ?: return body
        return when {
            body.isBlank() -> m.label
            m.pending || m.parts.isNotEmpty() -> m.label + ": " + body
            else -> body
        }
    }
}

/** Вложение MMS (строка content://mms/part). Текст и SMIL сюда не попадают: текст уже в Msg.body. */
data class MmsPart(val id: Long, val type: String, val name: String?) {
    val isImage get() = type.startsWith("image/")
    val isVideo get() = type.startsWith("video/")
    val isAudio get() = type.startsWith("audio/")
}

data class MmsInfo(
    /** _id в content://mms. */
    val rowId: Long,
    val parts: List<MmsPart>,
    /** Участники групповой переписки (кроме себя, если свой номер известен); null — обычный диалог. */
    val members: List<String>?,
    /** Ещё не загружено: в базе только извещение (m-notification-ind). */
    val pending: Boolean,
    /** Состояние загрузки (столбец st, как у системного приложения): см. MmsStore.ST_*. */
    val state: Int,
    /** Размер, байт (из извещения или файла). */
    val size: Long,
    /** Срок хранения у оператора, мс (0 — не указан). */
    val expiry: Long,
    /** Когда началась последняя загрузка, мс (0 — не начиналась в этом приложении). */
    val started: Long,
) {
    val group get() = members != null
    val label: String get() {
        val images = parts.count { it.isImage }
        return when {
            pending -> "MMS не загружено"
            images > 1 -> "Фото ($images)"
            images == 1 -> "Фото"
            parts.any { it.isVideo } -> "Видео"
            parts.any { it.isAudio } -> "Аудио"
            parts.isNotEmpty() -> "Вложение"
            else -> "MMS"
        }
    }
}

data class Item(val msg: Msg, val verdict: Verdict, val sender: SenderInfo)

data class Conversation(
    val threadId: Long,
    val address: String,
    val last: Item,
    val unread: Int,
    val sender: SenderInfo,
    /** Групповой MMS-чат: «Группа: имена»; null — обычный диалог (название — sender.display). */
    val title: String? = null,
)

data class Snapshot(
    val loaded: Boolean,
    val conversations: List<Conversation>,
    /** Скрытое фильтром или вручную, кроме чёрного списка. */
    val spam: List<Item>,
    val threads: Map<Long, List<Item>>,
    /** Скрытое от отправителей из чёрного списка (правило allSpam). */
    val blocked: List<Item> = emptyList(),
    /** Кто в чёрном списке: ключи Senders.prefKey. */
    val blockedKeys: Set<String> = emptySet(),
) {
    companion object { val EMPTY = Snapshot(false, emptyList(), emptyList(), emptyMap()) }
}
