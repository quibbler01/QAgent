package com.example.zhipuquota.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger

private val Context.themeDataStore by preferencesDataStore(name = "theme_prefs")

/**
 * 主题模式：0=跟随系统（默认） 1=深色 2=亮色。
 * 旧布尔键 light_theme 迁移（false→1 / true→2；从未写过→0 跟随系统）。
 * 内存权威缓存 + 双写（同 AppSettings 策略）：Now()/Flow 首发零闪烁。
 */
class ThemeStore(private val context: Context) {

    private val modeKey = intPreferencesKey("theme_mode")
    private val legacyKey = booleanPreferencesKey("light_theme")

    /** 落盘原始值：无 mode 时按旧布尔键换算，都没有则跟随系统。 */
    private fun storedMode(p: Preferences): Int =
        p[modeKey] ?: p[legacyKey]?.let { if (it) 2 else 1 } ?: 0

    private val cache = AtomicInteger(
        runBlocking { storedMode(context.themeDataStore.data.first()) }
    )

    val themeModeFlow: Flow<Int> = flow {
        emit(cache.get())
        emitAll(context.themeDataStore.data.map(::storedMode))
    }

    suspend fun setThemeMode(mode: Int) {
        cache.set(mode)
        context.themeDataStore.edit {
            it[modeKey] = mode
            if (legacyKey in it) it.remove(legacyKey)   // 迁移完成，清除旧键
        }
    }

    /** 同步 getter（内存权威值）：collectAsState 的 initial 用。 */
    fun modeNow(): Int = cache.get()
}
