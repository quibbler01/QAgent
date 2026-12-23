package com.example.zhipuquota.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

private val Context.settingsDataStore by preferencesDataStore(name = "app_settings")

/**
 * 全局应用设置（除主题外的所有设置项，集中一处）。
 *
 * 防闪烁核心：**内存权威缓存**。启动时从 DataStore 一次载入；每次写入同步双写（内存 + DataStore）。
 * collectAsState 的 initial 走 Now()（读内存，永远最新）→ 首帧即真实值；
 * Flow 首发也读内存，随后接 DataStore 流。
 * （仅启动快照会在运行中过期——改 30s 后返回仍闪 15s 的教训。）
 */
class AppSettings(private val context: Context) {

    private object Keys {
        val systemPrompt = stringPreferencesKey("system_prompt")
        val langMode = intPreferencesKey("lang_mode")
        val enterSend = booleanPreferencesKey("enter_send")
        val fontScale = intPreferencesKey("font_scale")   // 0=小 1=标准 2=大
        val preferredKeyId = stringPreferencesKey("preferred_key_id")
        val thinkingExpanded = booleanPreferencesKey("thinking_expanded")
        val notifDoneEnabled = booleanPreferencesKey("notif_done_enabled")
        val notifKeepAlive = booleanPreferencesKey("notif_keep_alive")
        val maxTokens = intPreferencesKey("max_tokens")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val connectTimeout = intPreferencesKey("connect_timeout_sec")
        val schedulesEnabled = booleanPreferencesKey("schedules_enabled")
        val disabledSkills = stringSetPreferencesKey("disabled_skills")
        val disabledTools = stringSetPreferencesKey("disabled_tools")
        val quotaTwoColumns = booleanPreferencesKey("quota_two_columns")
        val timeCardView = booleanPreferencesKey("time_card_view")
        val showMsgTime = booleanPreferencesKey("show_msg_time")
        val autoTts = booleanPreferencesKey("auto_tts")
        val contextWindowDefault = intPreferencesKey("context_window_default")
        val modelContextWindows = stringPreferencesKey("model_context_windows")
    }

    /** 权威内存缓存（key.name → value）：启动载入，写入同步更新。 */
    private val cache = ConcurrentHashMap<String, Any?>()

    init {
        val snap = runBlocking { context.settingsDataStore.data.first() }
        snap.asMap().forEach { (k, v) -> cache[k.name] = v }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> read(key: Preferences.Key<T>, default: T): T =
        (cache[key.name] as? T) ?: default

    /** 双写：内存即时（Now() 与 Flow 首发立刻可见），DataStore 持久化。 */
    private suspend fun <T> write(key: Preferences.Key<T>, v: T) {
        cache[key.name] = v
        context.settingsDataStore.edit { it[key] = v }
    }

    /** 内存值优先的首发 Flow：emit(内存值) → emitAll(DataStore 流)。 */
    private fun <T> cachedFlow(key: Preferences.Key<T>, default: T): Flow<T> = flow {
        emit(read(key, default))
        emitAll(context.settingsDataStore.data.map { it[key] ?: default })
    }

    val systemPromptFlow: Flow<String> = cachedFlow(Keys.systemPrompt, "")
    suspend fun setSystemPrompt(v: String) = write(Keys.systemPrompt, v)

    /** 语言模式：0=跟随系统 1=中文 2=English。 */
    val langModeFlow: Flow<Int> = cachedFlow(Keys.langMode, 0)
    suspend fun setLangMode(v: Int) = write(Keys.langMode, v)

    /** Enter 行为：true=发送（默认） / false=换行。 */
    val enterSendFlow: Flow<Boolean> = cachedFlow(Keys.enterSend, true)
    suspend fun setEnterSend(v: Boolean) = write(Keys.enterSend, v)

    /** 消息字号：0=小 1=标准（默认） 2=大。 */
    val fontScaleFlow: Flow<Int> = cachedFlow(Keys.fontScale, 1)
    suspend fun setFontScale(v: Int) = write(Keys.fontScale, v)

    /** 默认 Key 偏好：quickCreate 优先用它（空 = 自动选余量最大的）。 */
    val preferredKeyIdFlow: Flow<String> = cachedFlow(Keys.preferredKeyId, "")
    suspend fun setPreferredKeyId(v: String) = write(Keys.preferredKeyId, v)

    /** 思考块默认展开：true=消息加载后思考直接可见。 */
    val thinkingExpandedFlow: Flow<Boolean> = cachedFlow(Keys.thinkingExpanded, false)
    suspend fun setThinkingExpanded(v: Boolean) = write(Keys.thinkingExpanded, v)

    /** 完成通知开关（后台回复完成的系统通知）。 */
    val notifDoneEnabledFlow: Flow<Boolean> = cachedFlow(Keys.notifDoneEnabled, true)
    suspend fun setNotifDoneEnabled(v: Boolean) = write(Keys.notifDoneEnabled, v)

    /** 保活常驻通知开关（关闭后仅保活服务无前台通知，Android 会静默但可能被杀）。 */
    val notifKeepAliveFlow: Flow<Boolean> = cachedFlow(Keys.notifKeepAlive, true)
    suspend fun setNotifKeepAlive(v: Boolean) = write(Keys.notifKeepAlive, v)

    /** 请求 maxTokens（默认 8192）。 */
    val maxTokensFlow: Flow<Int> = cachedFlow(Keys.maxTokens, 8192)
    suspend fun setMaxTokens(v: Int) = write(Keys.maxTokens, v)

    /** 动态取色主题（Android 12+）。 */
    val dynamicColorFlow: Flow<Boolean> = cachedFlow(Keys.dynamicColor, false)
    suspend fun setDynamicColor(v: Boolean) = write(Keys.dynamicColor, v)

    /** 连接超时秒数（默认 15）。 */
    val connectTimeoutFlow: Flow<Int> = cachedFlow(Keys.connectTimeout, 15)
    suspend fun setConnectTimeout(v: Int) = write(Keys.connectTimeout, v)

    /** 定时任务总开关（关闭后到点的任务不发起回合，闹钟照常触发但跳过）。 */
    val schedulesEnabledFlow: Flow<Boolean> = cachedFlow(Keys.schedulesEnabled, true)
    suspend fun setSchedulesEnabled(v: Boolean) = write(Keys.schedulesEnabled, v)

    /** 用量页双列网格展示（false=单列列表，默认；记住上次手动切换）。 */
    val quotaTwoColumnsFlow: Flow<Boolean> = cachedFlow(Keys.quotaTwoColumns, false)
    suspend fun setQuotaTwoColumns(v: Boolean) = write(Keys.quotaTwoColumns, v)

    /** 计时页卡片视图（false=列表视图，默认卡片；记住上次手动切换）。 */
    val timeCardViewFlow: Flow<Boolean> = cachedFlow(Keys.timeCardView, true)
    suspend fun setTimeCardView(v: Boolean) = write(Keys.timeCardView, v)

    /** 消息卡片下方显示时间（秒级，默认开启）。 */
    val showMsgTimeFlow: Flow<Boolean> = cachedFlow(Keys.showMsgTime, true)
    suspend fun setShowMsgTime(v: Boolean) = write(Keys.showMsgTime, v)

    /** 自动语音播报模型回复（默认开启；离开会话或退后台即停，不续播）。 */
    val autoTtsFlow: Flow<Boolean> = cachedFlow(Keys.autoTts, true)
    suspend fun setAutoTts(v: Boolean) = write(Keys.autoTts, v)

    /** 默认上下文窗口（token）：未单独覆盖的模型按此算占比与裁剪预算（GLM 常见 128K）。 */
    val contextWindowDefaultFlow: Flow<Int> = cachedFlow(Keys.contextWindowDefault, DEFAULT_CONTEXT_WINDOW)
    suspend fun setContextWindowDefault(v: Int) = write(Keys.contextWindowDefault, v)

    /** 每模型上下文窗口覆盖（modelId → token，跨 provider 按 modelId 全局生效）。 */
    val modelContextWindowsFlow: Flow<Map<String, Int>> =
        cachedFlow(Keys.modelContextWindows, "").map(::decodeWindows)
    suspend fun setModelContextWindow(model: String, window: Int?) {
        val cur = decodeWindows(read(Keys.modelContextWindows, "")).toMutableMap()
        if (window == null) cur.remove(model) else cur[model] = window
        write(Keys.modelContextWindows, windowsJson.encodeToString(windowsSerializer, cur))
    }

    /** 模型生效窗口：覆盖优先，否则默认（0 = 未配置，调用方自行兜底）。 */
    fun contextWindowFor(model: String): Int =
        modelContextWindowsNow()[model] ?: contextWindowDefaultNow()

    /** 禁用的技能名集合（索引不注入；安装默认启用 = 不在集合中）。 */
    val disabledSkillsFlow: Flow<Set<String>> = cachedFlow(Keys.disabledSkills, emptySet())

    suspend fun setSkillEnabled(name: String, enabled: Boolean) {
        val cur = read(Keys.disabledSkills, emptySet<String>()).toMutableSet()
        if (enabled) cur.remove(name) else cur.add(name)
        write(Keys.disabledSkills, cur)
    }

    /** 禁用的内置工具名集合（核心工具除外；默认全部启用 = 空集合）。 */
    val disabledToolsFlow: Flow<Set<String>> = cachedFlow(Keys.disabledTools, emptySet())

    suspend fun setToolEnabled(name: String, enabled: Boolean) {
        val cur = read(Keys.disabledTools, emptySet<String>()).toMutableSet()
        if (enabled) cur.remove(name) else cur.add(name)
        write(Keys.disabledTools, cur)
    }

    /** 清空全部设置项（清空全部数据用；语言保留跟随系统）。 */
    suspend fun clearAll() {
        cache.clear()
        context.settingsDataStore.edit { it.clear() }
    }

    // ---- 同步 getter（读内存权威缓存）：collectAsState 的 initial 用，首帧即真实值 ----

    fun systemPromptNow(): String = read(Keys.systemPrompt, "")
    fun langModeNow(): Int = read(Keys.langMode, 0)
    fun enterSendNow(): Boolean = read(Keys.enterSend, true)
    fun fontScaleNow(): Int = read(Keys.fontScale, 1)
    fun preferredKeyIdNow(): String = read(Keys.preferredKeyId, "")
    fun thinkingExpandedNow(): Boolean = read(Keys.thinkingExpanded, false)
    fun notifDoneEnabledNow(): Boolean = read(Keys.notifDoneEnabled, true)
    fun notifKeepAliveNow(): Boolean = read(Keys.notifKeepAlive, true)
    fun maxTokensNow(): Int = read(Keys.maxTokens, 8192)
    fun dynamicColorNow(): Boolean = read(Keys.dynamicColor, false)
    fun connectTimeoutNow(): Int = read(Keys.connectTimeout, 15)
    fun schedulesEnabledNow(): Boolean = read(Keys.schedulesEnabled, true)
    fun quotaTwoColumnsNow(): Boolean = read(Keys.quotaTwoColumns, false)
    fun timeCardViewNow(): Boolean = read(Keys.timeCardView, true)
    fun showMsgTimeNow(): Boolean = read(Keys.showMsgTime, true)
    fun autoTtsNow(): Boolean = read(Keys.autoTts, true)
    fun disabledSkillsNow(): Set<String> = read(Keys.disabledSkills, emptySet())
    fun disabledToolsNow(): Set<String> = read(Keys.disabledTools, emptySet())
    fun contextWindowDefaultNow(): Int = read(Keys.contextWindowDefault, DEFAULT_CONTEXT_WINDOW)
    fun modelContextWindowsNow(): Map<String, Int> = decodeWindows(read(Keys.modelContextWindows, ""))

    // ---- 上下文窗口 map 的 JSON 编解码 ----

    private val windowsJson = Json { ignoreUnknownKeys = true }
    private val windowsSerializer = MapSerializer(String.serializer(), Int.serializer())

    private fun decodeWindows(raw: String): Map<String, Int> =
        if (raw.isBlank()) emptyMap()
        else runCatching { windowsJson.decodeFromString(windowsSerializer, raw) }.getOrDefault(emptyMap())

    companion object {
        /** 默认上下文窗口 128K（GLM 系主流；Anthropic 200K 级用每模型覆盖调高）。 */
        const val DEFAULT_CONTEXT_WINDOW = 131_072
    }
}
