package app.phoneapps.sms.data

import android.provider.Telephony.Sms
import app.phoneapps.sms.smart.SenderInfo
import app.phoneapps.sms.smart.Verdict

data class Msg(
    val id: Long,
    val threadId: Long,
    val address: String,
    val body: String,
    val date: Long,
    val type: Int,
    val read: Boolean,
    val subId: Int,
) {
    val incoming get() = type == Sms.MESSAGE_TYPE_INBOX
    val failed get() = type == Sms.MESSAGE_TYPE_FAILED
    val pending get() = type == Sms.MESSAGE_TYPE_OUTBOX || type == Sms.MESSAGE_TYPE_QUEUED
}

data class Item(val msg: Msg, val verdict: Verdict, val sender: SenderInfo)

data class Conversation(
    val threadId: Long,
    val address: String,
    val last: Item,
    val unread: Int,
    val sender: SenderInfo,
)

data class Snapshot(
    val loaded: Boolean,
    val conversations: List<Conversation>,
    val spam: List<Item>,
    val threads: Map<Long, List<Item>>,
) {
    companion object { val EMPTY = Snapshot(false, emptyList(), emptyList(), emptyMap()) }
}
