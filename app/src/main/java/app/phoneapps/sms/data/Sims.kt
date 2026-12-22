package app.phoneapps.sms.data

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import app.phoneapps.sms.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow

/** Включённая SIM или eSIM. */
data class Sim(val subId: Int, val slot: Int, val label: String)

/** Все включённые SIM и eSIM, сколько бы их ни было. Названия Android даёт только с разрешением «Телефон». */
object Sims {
    val state = MutableStateFlow<List<Sim>>(emptyList())
    /** SIM в телефоне несколько, но списка нет: не выдано разрешение. */
    val needPermission = MutableStateFlow(false)

    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    /** Перечитать список (binder-запросы: не в главном потоке). */
    @SuppressLint("MissingPermission")
    fun refresh(ctx: Context) {
        if (BuildConfig.DEMO) return
        val ok = allowed(ctx)
        state.value = if (!ok) emptyList() else runCatching {
            ctx.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty().sortedBy { it.simSlotIndex }
                .map { Sim(it.subscriptionId, it.simSlotIndex, SimLabel.of(it.simSlotIndex, it.isEmbedded, it.displayName?.toString().orEmpty())) }
        }.getOrDefault(emptyList())
        needPermission.value = !ok && readySlots(ctx) > 1
    }

    /** Сколько слотов с работающей картой: это видно и без разрешения. */
    private fun readySlots(ctx: Context): Int = runCatching {
        val tm = ctx.getSystemService(TelephonyManager::class.java)
        @Suppress("DEPRECATION") val slots = if (Build.VERSION.SDK_INT >= 30) tm.activeModemCount else tm.phoneCount
        (0 until slots).count { tm.getSimState(it) == TelephonyManager.SIM_STATE_READY }
    }.getOrDefault(1)

    /** Подпись SIM у сообщения; null — SIM одна или карту уже вынули. */
    fun label(subId: Int): String? = state.value.let { l -> if (l.size > 1) l.firstOrNull { it.subId == subId }?.label else null }

    fun pick(chosen: Int, last: Int): Int = SimPick.of(chosen, last, SubscriptionManager.getDefaultSmsSubscriptionId(), state.value.map { it.subId })
}
