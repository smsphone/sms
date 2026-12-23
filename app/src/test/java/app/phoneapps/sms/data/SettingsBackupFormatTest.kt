package app.phoneapps.sms.data

import app.phoneapps.sms.ui.Look
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate

/** Экспорт/импорт настроек сообщений. Отправители выдуманные. */
class SettingsBackupFormatTest {
    private val custom = AppSettings(
        themeMode = ThemeMode.LIGHT, dynamicColor = false, seedColor = SEED_COLORS[5], amoled = true, fontScale = 1.1f,
        bubbleRadius = 9, bubbleStyle = BubbleStyle.FILLED, compactList = true, showAvatars = false, filterEnabled = false,
        notifySpam = true, bankBadges = false, riskWarnings = false, otpCopyAction = false, lockScreenPreview = true,
        pinned = listOf("70000000002", "EXAMPLEBANK"),
    )
    private val senders = mapOf("EXAMPLEBANK" to SenderPref(trusted = true, allSpam = false), "70000000001" to SenderPref(trusted = false, allSpam = true))
    private val sounds = listOf(SenderSound("EXAMPLESHOP", "content://media/internal/audio/media/1", 3, "ExampleShop"), SenderSound("70000000002", "", 1, "+70000000002"))
    private val looks = mapOf(
        "EXAMPLEBANK" to Look(color = 0xFF1E88E5.toInt(), icon = "bank"),
        "70000000001" to Look(emoji = "🤖"),
        "70000000002" to Look(image = "/data/x/looks/a.jpg"),
    )

    private fun export(s: AppSettings = custom) = SmsBackupFormat.encode(s, senders, sounds, looks, "2026-12-18T10:00:00+03:00")

    @Test fun roundTripGivesSameSettings() {
        val b = SmsBackupFormat.decode(export())
        assertEquals(custom, b.settings!!.applyTo(AppSettings()))
        assertEquals(SmsBackupFormat.settingsFields, b.settings!!.fields)
        assertEquals(senders, b.senders)
        // Версия канала в файл не пишется: её назначает телефон при импорте.
        assertEquals(sounds.map { it.copy(ver = 0) }, b.sounds)
        assertEquals(mapOf("EXAMPLEBANK" to Look(color = 0xFF1E88E5.toInt(), icon = "bank"), "70000000001" to Look(emoji = "🤖")), b.looks)
        assertEquals("2026-12-18T10:00:00+03:00", b.exportedAt)
    }

    @Test fun defaultsRoundTrip() {
        assertEquals(AppSettings(), SmsBackupFormat.decode(export(AppSettings())).settings!!.applyTo(custom))
    }

    @Test fun everySettingIsExported() {
        val names = AppSettings::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet()
        assertEquals(names, SmsBackupFormat.settingsFields.toSet())
        assertEquals(names, JSONObject(export()).getJSONObject("settings").keySet())
    }

    @Test fun header() {
        val o = JSONObject(export())
        assertEquals("app.phoneapps.sms", o.getString("app"))
        assertEquals(1, o.getInt("schema_version"))
        assertEquals(setOf("senders", "sounds", "looks"), o.getJSONObject("local").keySet())
        assertEquals("Сообщения-настройки-2026-12-18.json", SmsBackupFormat.fileName(LocalDate.of(2026, 12, 18)))
    }

    @Test fun unknownFieldsIgnoredMissingKept() {
        val text = """{"app":"app.phoneapps.sms","schema_version":1,"extra":true,
            "settings":{"notifySpam":true,"bubbleRadius":12,"bubbleStyle":"ROUND","fontScale":"big","unknown":1},
            "local":{"senders":{"EXAMPLE":{"trusted":true,"color":"x"},"NOBODY":{"trusted":false}},"other":{}}}"""
        val b = SmsBackupFormat.decode(text)
        assertEquals(custom.copy(notifySpam = true, bubbleRadius = 12), b.settings!!.applyTo(custom))
        assertEquals(listOf("bubbleRadius", "notifySpam"), b.settings!!.fields)
        assertEquals(mapOf("EXAMPLE" to SenderPref(trusted = true, allSpam = false)), b.senders)
        assertNull("раздела нет — не трогаем", b.sounds)
        assertNull(b.looks)
        assertEquals(listOf("Параметры настроек: 2", "Правила отправителей: 1 (доверенных — 1, в чёрном списке — 0)"), SmsBackupFormat.summary(b))
    }

    @Test fun foreignAppRejected() {
        assertRejected(JSONObject(export()).put("app", "app.phoneapps.calls").toString(), "другого приложения")
        assertRejected(JSONObject(export()).apply { remove("app") }.toString(), "не файл настроек")
    }

    @Test fun newerSchemaRejected() {
        assertRejected(JSONObject(export()).put("schema_version", 2).toString(), "новой версией")
        assertRejected(JSONObject(export()).apply { remove("schema_version") }.toString(), "нет версии")
    }

    @Test fun brokenFileRejected() {
        assertRejected("", "повреждён")
        assertRejected("{\"app\":\"app.phoneapps.sms\",\"schema_version\":1,\"settings\":{", "повреждён")
        assertRejected("hello", "повреждён")
        assertRejected("{\"app\":\"app.phoneapps.sms\",\"schema_version\":1,\"settings\":7}", "нет настроек")
    }

    @Test fun mergeKeepsLocalPhotos() {
        val current = mapOf("A" to Look(color = 1, image = "/p/a.jpg"), "B" to Look(image = "/p/b.jpg"), "C" to Look(icon = "star"))
        val m = SmsBackupFormat.mergeLooks(current, mapOf("A" to Look(color = 2), "D" to Look(emoji = "📦")))
        assertEquals(Look(color = 2, image = "/p/a.jpg"), m["A"])
        assertEquals(Look(image = "/p/b.jpg"), m["B"])
        assertFalse("C" in m)
        assertEquals(Look(emoji = "📦"), m["D"])
    }

    private fun assertRejected(text: String, part: String) {
        try {
            SmsBackupFormat.decode(text)
            fail("файл должен быть отклонён: $text")
        } catch (e: BackupException) {
            assertTrue(e.message!!, e.message!!.contains(part))
        }
    }
}
