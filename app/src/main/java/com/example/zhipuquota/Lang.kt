package com.example.zhipuquota

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 应用语言管理：跟随系统（默认）/ 中文 / English。
 * 离线环境无 appcompat，走手动资源切换：维护语言状态，appString() 按状态
 * 从对应 locale 的 Resources 取字符串，状态变化触发重组即时生效（无 Activity 重建）。
 */
object Lang {
    const val MODE_SYSTEM = 0
    const val MODE_ZH = 1
    const val MODE_EN = 2

    /** 手动选择的模式；MODE_SYSTEM 时落 resolved（跟随系统）。 */
    private val _mode = MutableStateFlow(MODE_SYSTEM)
    val mode: StateFlow<Int> = _mode.asStateFlow()

    private val _resolved = MutableStateFlow(false)   // false=zh true=en
    /** 实际生效语言（true=English）。 */
    val english: StateFlow<Boolean> = _resolved.asStateFlow()

    fun init(context: Context, persisted: Int) {
        _mode.value = persisted
        resolve(context)
    }

    fun set(context: Context, newMode: Int) {
        _mode.value = newMode
        resolve(context)
    }

    private fun resolve(context: Context) {
        val sysEn = context.resources.configuration.locales[0]?.language == "en"
        _resolved.value = when (_mode.value) {
            MODE_ZH -> false
            MODE_EN -> true
            else -> sysEn
        }
    }

    /** 当前生效 locale 下的 Resources（en 用独立 Configuration 实例）。 */
    fun resources(context: Context): Resources {
        if (!_resolved.value) return context.resources
        val conf = Configuration(context.resources.configuration)
        conf.setLocale(java.util.Locale.ENGLISH)
        return context.createConfigurationContext(conf).resources
    }
}

/** 组合内取字符串：appString(R.string.xxx, args...)。按当前语言解析。 */
@Composable
fun appString(id: Int, vararg args: Any): String {
    val context = LocalContext.current
    val en by Lang.english.collectAsState()
    // 缓存键必须含参数内容（contentToString）：曾用 args.size 导致带参字符串
    // 首次格式化后永久缓存旧值（如「下次 09-24」不随编辑刷新），重进才恢复
    return remember(id, en, context, args.contentToString()) {
        val res = Lang.resources(context)
        if (args.isEmpty()) res.getString(id) else res.getString(id, *args)
    }
}

/** 非组合上下文取字符串（通知/Service/Toast）：Lang.str(context, R.string.xxx, args...)。 */
fun str(context: Context, id: Int, vararg args: Any): String {
    val res = Lang.resources(context)
    return if (args.isEmpty()) res.getString(id) else res.getString(id, *args)
}
