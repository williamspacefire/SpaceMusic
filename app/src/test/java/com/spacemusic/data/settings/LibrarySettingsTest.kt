package com.spacemusic.data.settings

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.spacemusic.auth.AuthStore
import com.spacemusic.data.LocalMediaRepository
import com.spacemusic.fakePreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The choices about the library that have to be there after a restart, and those an earlier version left. */
@Suppress("UNCHECKED_CAST")
class LibrarySettingsTest {

    private val stored = fakePreferences()
    private val files = mapOf("prefs" to stored, "authStore" to AuthStore(KeepsNothing()))
    private val before = files.keys.associateWith { field(it).get(AppSettings) }
    private val flows = AppSettings::class.java.declaredFields.filter { MutableStateFlow::class.java.isAssignableFrom(it.type) }
        .map { it.isAccessible = true; it.get(AppSettings) as MutableStateFlow<Any?> }
    private val values = flows.map { it.value }

    /** A device whose every preference file starts out empty. */
    private class KeepsNothing : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = fakePreferences()
        override fun getApplicationContext() = this
    }

    private fun field(name: String) = AppSettings::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Before
    fun start() = files.forEach { (name, file) -> field(name).set(AppSettings, file) }

    @After
    fun stop() {
        before.forEach { (name, file) -> field(name).set(AppSettings, file) }
        flows.zip(values) { flow, value -> flow.value = value }
    }

    private fun restart() = AppSettings.reload()

    @Test
    fun `each place's AI is switched on its own, and stays as it was left`() {
        assertTrue(AiPlace.entries.all(AppSettings::aiIn))
        AppSettings.setAiIn(AiPlace.RECENTLY_ADDED, false)
        AppSettings.setAiIn(AiPlace.QUEUE, false)
        assertFalse("the queue's own button says the same", AppSettings.queueAi.value)
        AppSettings.aiOff.value = emptySet()
        AppSettings.queueAi.value = true
        restart()
        assertEquals(setOf(AiPlace.QUEUE, AiPlace.RECENTLY_ADDED), AiPlace.entries.filterNot(AppSettings::aiIn).toSet())
        AppSettings.setAiIn(AiPlace.RECENTLY_ADDED, true)
        AppSettings.setAiIn(AiPlace.QUEUE, true)
        restart()
        assertTrue(AiPlace.entries.all(AppSettings::aiIn))
    }

    @Test
    fun `what was chosen before there was more to choose from is kept`() {
        stored.edit().putString("subsonic_sync_periodicity", "WEEKLY").putString("audio_quality_download", "STANDARD")
            .putString("audio_quality_wifi", "HIGH").putString("audio_quality_cellular", "LOW").apply()
        restart()
        assertEquals(SyncPeriodicity.WEEKLY, AppSettings.subsonicSyncPeriodicity.value)
        assertEquals(AudioQuality.KBPS_128, AppSettings.downloadQuality.value)
        assertEquals(AudioQuality.HIGH, AppSettings.audioQualityWifi.value)
        assertEquals(AudioQuality.LOW, AppSettings.audioQualityCellular.value)
    }

    @Test
    fun `the sync runs from hourly to monthly, or not at all`() {
        assertEquals(listOf(null, 1, 3, 6, 12, 24, 72, 168, 720), SyncPeriodicity.entries.map { it.hours })
    }

    @Test
    fun `with Local Music off the device is not looked through`() {
        AppSettings.setLocalMusicEnabled(false)
        assertEquals(0, runBlocking { LocalMediaRepository.getLocalMusic(ContextWrapper(null)) }.size)
        AppSettings.localMusicEnabled.value = true
        restart()
        assertFalse(AppSettings.localMusicEnabled.value)
    }
}
