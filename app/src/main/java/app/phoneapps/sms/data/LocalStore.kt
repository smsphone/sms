package app.phoneapps.sms.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class SenderPref(val trusted: Boolean, val allSpam: Boolean)

/** Свой звук отправителя. uri = "" — без звука. ver растёт при каждой смене: звук канала Android после создания не меняется. */
data class SenderSound(val key: String, val uri: String, val ver: Int, val label: String)

/**
 * Собственные данные приложения. Сами SMS живут в системном хранилище Telephony;
 * здесь только решения пользователя: «не спам» / «спам» для сообщения и правила отправителя.
 */
class LocalStore(ctx: Context) : SQLiteOpenHelper(ctx, "local.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        // fp — отпечаток сообщения (адрес, время, текст): id SMS в системной базе после удаления может достаться новому.
        db.execSQL("CREATE TABLE overrides(msg_id INTEGER PRIMARY KEY, hidden INTEGER NOT NULL, fp TEXT)")
        db.execSQL("CREATE TABLE senders(skey TEXT PRIMARY KEY, trusted INTEGER NOT NULL DEFAULT 0, all_spam INTEGER NOT NULL DEFAULT 0)")
        createSounds(db)
    }

    private fun createSounds(db: SQLiteDatabase) =
        db.execSQL("CREATE TABLE IF NOT EXISTS sounds(skey TEXT PRIMARY KEY, uri TEXT NOT NULL, ver INTEGER NOT NULL, label TEXT NOT NULL DEFAULT '')")

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createSounds(db)
        if (oldVersion < 3) db.execSQL("ALTER TABLE overrides ADD COLUMN fp TEXT")
    }

    fun sound(key: String): SenderSound? =
        readableDatabase.rawQuery("SELECT skey, uri, ver, label FROM sounds WHERE skey=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) SenderSound(c.getString(0), c.getString(1), c.getInt(2), c.getString(3)) else null
        }

    fun sounds(): List<SenderSound> =
        readableDatabase.rawQuery("SELECT skey, uri, ver, label FROM sounds ORDER BY label", null).use { c ->
            buildList { while (c.moveToNext()) add(SenderSound(c.getString(0), c.getString(1), c.getInt(2), c.getString(3))) }
        }

    fun putSound(s: SenderSound) {
        writableDatabase.insertWithOnConflict("sounds", null, ContentValues().apply {
            put("skey", s.key); put("uri", s.uri); put("ver", s.ver); put("label", s.label)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteSound(key: String) { writableDatabase.delete("sounds", "skey=?", arrayOf(key)) }

    fun overrides(): Map<Long, Boolean> {
        val m = HashMap<Long, Boolean>()
        readableDatabase.rawQuery("SELECT msg_id, hidden FROM overrides", null).use { c ->
            while (c.moveToNext()) m[c.getLong(0)] = c.getInt(1) != 0
        }
        return m
    }

    /** fp — LocalStore.fingerprint сообщения; null — без проверки (старые отметки, демо). */
    fun setOverride(msgId: Long, hidden: Boolean?, fp: String? = null) {
        if (hidden == null) writableDatabase.delete("overrides", "msg_id=?", arrayOf(msgId.toString()))
        else writableDatabase.insertWithOnConflict("overrides", null, ContentValues().apply {
            put("msg_id", msgId); put("hidden", if (hidden) 1 else 0); if (fp != null) put("fp", fp) else putNull("fp")
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Отпечатки отметок: по ним видно, что под тем же id уже другое сообщение. */
    fun overrideFingerprints(): Map<Long, String> {
        val m = HashMap<Long, String>()
        readableDatabase.rawQuery("SELECT msg_id, fp FROM overrides WHERE fp IS NOT NULL", null).use { c ->
            while (c.moveToNext()) m[c.getLong(0)] = c.getString(1)
        }
        return m
    }

    /** Убрать отметки удалённых или подменённых сообщений одной транзакцией. */
    fun dropOverrides(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) db.delete("overrides", "msg_id=?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    companion object {
        /** Отпечаток SMS: адрес, время и текст. Не хранит сам текст. */
        fun fingerprint(address: String, date: Long, body: String): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            val h = md.digest("$address\u0000$date\u0000$body".toByteArray(Charsets.UTF_8))
            return h.take(12).joinToString("") { "%02x".format(it) }
        }
    }

    fun senderPrefs(): Map<String, SenderPref> {
        val m = HashMap<String, SenderPref>()
        readableDatabase.rawQuery("SELECT skey, trusted, all_spam FROM senders", null).use { c ->
            while (c.moveToNext()) m[c.getString(0)] = SenderPref(c.getInt(1) != 0, c.getInt(2) != 0)
        }
        return m
    }

    /**
     * Импорт настроек: заменить правила отправителей и свои звуки одной транзакцией; null — раздел не трогать.
     * Версия звука растёт, чтобы канал уведомлений создался заново. Возвращает ключи, чьи каналы надо удалить.
     */
    fun replaceRules(senders: Map<String, SenderPref>?, sounds: List<SenderSound>?): Set<String> {
        val db = writableDatabase
        val affected = HashSet<String>()
        db.beginTransaction()
        try {
            if (senders != null) {
                db.delete("senders", null, null)
                for ((k, p) in senders) if (p.trusted || p.allSpam) db.insertWithOnConflict("senders", null, ContentValues().apply {
                    put("skey", k); put("trusted", if (p.trusted) 1 else 0); put("all_spam", if (p.allSpam) 1 else 0)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            if (sounds != null) {
                val old = sounds().associateBy { it.key }
                affected += old.keys
                db.delete("sounds", null, null)
                for (s in sounds) {
                    affected += s.key
                    db.insertWithOnConflict("sounds", null, ContentValues().apply {
                        put("skey", s.key); put("uri", s.uri); put("ver", (old[s.key]?.ver ?: 0) + 1); put("label", s.label)
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return affected
    }

    fun setSender(key: String, trusted: Boolean, allSpam: Boolean) {
        if (!trusted && !allSpam) writableDatabase.delete("senders", "skey=?", arrayOf(key))
        else writableDatabase.insertWithOnConflict("senders", null, ContentValues().apply {
            put("skey", key); put("trusted", if (trusted) 1 else 0); put("all_spam", if (allSpam) 1 else 0)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
