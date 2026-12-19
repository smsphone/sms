package app.phoneapps.sms.data

import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate

/** Изменения в системном провайдере (SMS/MMS, контакты) как поток: наблюдатель живёт, пока поток собирают. */
fun ContentResolver.contentChanges(vararg uris: Uri): Flow<Unit> = callbackFlow {
    val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { trySend(Unit) }
    }
    for (u in uris) runCatching { registerContentObserver(u, true, obs) }
    awaitClose { unregisterContentObserver(obs) }
}.conflate()
