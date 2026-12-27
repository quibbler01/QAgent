package com.example.zhipuquota.data

import android.content.Context
import com.example.zhipuquota.AppLog
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * 一个 Provider 配置：展示名 + baseUrl + apiKey + 类型 + 模型列表。
 * 同一套结构同时管理 GLM Anthropic 兼容端点与真 Anthropic 端点的 key。
 */
@kotlinx.serialization.Serializable
data class ProviderKey(
    val id: String,               // 用 apiKey 前 12 位作稳定 id
    val name: String,             // 展示名，如 "刘康"
    val baseUrl: String,          // 如 https://open.bigmodel.cn/api/anthropic
    val apiKey: String,
    val type: String = TYPE_GLM,  // glm | anthropic
    val models: List<String> = emptyList(),   // /v1/models 拉取缓存或手动录入
    val defaultModel: String? = null,         // 新会话默认模型
    val available: Boolean = true             // key 是否可用（失效/被删= false，由用量探测回填）
) {
    val isGlm: Boolean get() = type == TYPE_GLM

    companion object {
        const val TYPE_GLM = "glm"
        const val TYPE_ANTHROPIC = "anthropic"

        /** GLM Anthropic 兼容端点（Claude Code 社区通用路径，探测结论待 A.2 回填确认）。 */
        const val GLM_BASE_URL = "https://open.bigmodel.cn/api/anthropic"
        const val ANTHROPIC_BASE_URL = "https://api.anthropic.com"

        /** thinking 块回传策略（探测前默认：GLM 丢弃 / Anthropic 保真）。 */
        fun replayThinking(key: ProviderKey): Boolean = !key.isGlm
    }
}

/**
 * 旧版数据迁移：旧 KeyStore 的 "name<TAB>key" 多行文本 → ProviderKey 列表。
 * 纯函数，便于单测。
 */
object ProviderMigration {

    /** 迁移来源：决定首次落盘内容与是否清理旧字段。 */
    data class Plan(val providers: List<ProviderKey>, val fromLegacy: Boolean, val fromDefault: Boolean)

    fun fromLegacyText(text: String, defaultGlmBaseUrl: String = ProviderKey.GLM_BASE_URL): List<ProviderKey> =
        text.split("\n")
            .mapNotNull { line ->
                val idx = line.indexOf('\t')
                if (idx <= 0) null else ProviderKey(
                    id = line.substring(idx + 1).take(12),
                    name = line.substring(0, idx),
                    baseUrl = defaultGlmBaseUrl,
                    apiKey = line.substring(idx + 1),
                    type = ProviderKey.TYPE_GLM
                )
            }

    /**
     * 给定当前存储的两个字段（新 JSON / 旧文本），决策首次落盘内容：
     * 新 JSON 有效 → 已迁移过（null）；否则旧文本可解析 → 迁移；否则默认 key。
     */
    fun plan(storedJson: String?, legacyText: String?): Plan? {
        if (storedJson != null && decodeJson(storedJson).isNotEmpty()) return null   // 已迁移
        val legacy = legacyText?.let(::fromLegacyText).orEmpty()
        return if (legacy.isNotEmpty()) Plan(legacy, fromLegacy = true, fromDefault = false)
        else Plan(DefaultProviders.KEYS, fromLegacy = false, fromDefault = true)
    }

    fun decodeJson(text: String): List<ProviderKey> =
        runCatching {
            Json { ignoreUnknownKeys = true }.decodeFromString(
                ListSerializer(ProviderKey.serializer()), text
            )
        }.getOrDefault(emptyList())
}

/**
 * 新装机器的默认 key：来自本机私有的种子文件 assets/default_providers.txt
 * （每行 `名称<TAB>apiKey`），该文件已在 .gitignore 中排除，仓库内不含任何真实 key。
 * 文件缺失时为空列表，用户可在「设置 → Provider」里手动添加。
 */
object DefaultProviders {
    /**
     * 种子版本：预置 key 有增改时 +1。已落盘的老安装按版本号一次性补齐缺失的种子 key
     * （按 apiKey 去重；版本再次升级时，用户此前删掉的种子 key 会被补回）。
     */
    const val SEED_VERSION = 2

    /** 私有种子资产名（不进 git）。 */
    const val ASSET_NAME = "default_providers.txt"

    @Volatile
    var KEYS: List<ProviderKey> = emptyList()
        private set

    /** 进程装配时读取私有种子；读取失败不影响启动。 */
    fun load(context: Context) {
        val text = runCatching {
            context.assets.open(ASSET_NAME).bufferedReader().use { it.readText() }
        }.getOrNull()
        KEYS = ProviderMigration.fromLegacyText(text.orEmpty())
        AppLog.i("DefaultProviders", "种子 key 载入 ${KEYS.size} 条")
    }
}

// 沿用旧版同一 DataStore 文件（zhipu_keys），以便读取并迁移旧格式数据。
// 注意：全进程只能有这一个 delegate 指向该文件，旧 KeyStore 已删除。
private val Context.providerDataStore by preferencesDataStore(name = "zhipu_keys")

private const val TAG = "ProviderKeyStore"

/**
 * Provider key 存储。序列化为 JSON 存单 key；首次启动按
 * 旧格式数据 → 默认 key 的优先级落盘（各自只落一次，之后以用户编辑为准）。
 */
class ProviderKeyStore(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true }
    private val providersKey = stringPreferencesKey("providers_json")
    private val legacyKey = stringPreferencesKey("keys_text")   // 旧版字段，迁移后清除
    private val seedVersionKey = intPreferencesKey("seed_version")   // 已补齐到的种子版本

    val providersFlow: Flow<List<ProviderKey>> = context.providerDataStore.data.map { p ->
        p[providersKey]?.let(::decode)
            ?: p[legacyKey]?.let { ProviderMigration.fromLegacyText(it) }
            ?: DefaultProviders.KEYS
    }

    /** 阻塞获取当前列表；首次触发时按迁移计划固化落盘并清理旧格式数据；
     *  种子版本落后时一次性补齐新增的预置 key（老安装也能拿到后来预置的 key）。 */
    suspend fun current(): List<ProviderKey> {
        val p = context.providerDataStore.data.first()
        val plan = ProviderMigration.plan(p[providersKey], p[legacyKey])
        if (plan != null) {
            AppLog.i(
                TAG,
                if (plan.fromLegacy) "从旧格式迁移 ${plan.providers.size} 个 key"
                else "首次落盘默认 key ${plan.providers.size} 个"
            )
            save(plan.providers)
            context.providerDataStore.edit { it[seedVersionKey] = DefaultProviders.SEED_VERSION }
            return plan.providers
        }
        var stored = p[providersKey]?.let { ProviderMigration.decodeJson(it) } ?: DefaultProviders.KEYS
        if ((p[seedVersionKey] ?: 0) < DefaultProviders.SEED_VERSION) {
            val missing = DefaultProviders.KEYS.filter { seed -> stored.none { it.apiKey == seed.apiKey } }
            if (missing.isNotEmpty()) {
                AppLog.i(TAG, "补齐新预置 key：${missing.joinToString { it.name }}")
                stored = stored + missing
                save(stored)
            }
            context.providerDataStore.edit { it[seedVersionKey] = DefaultProviders.SEED_VERSION }
        }
        return stored
    }

    /** 重置为默认种子 key（清空全部数据用）。 */
    suspend fun resetToSeed() {
        AppLog.w(TAG, "重置为默认种子 key")
        context.providerDataStore.edit {
            it.remove(providersKey)
            it.remove(legacyKey)
            it.remove(seedVersionKey)
        }
    }

    suspend fun save(items: List<ProviderKey>) {
        context.providerDataStore.edit { p ->
            p[providersKey] = json.encodeToString(ListSerializer(ProviderKey.serializer()), items)
            if (legacyKey in p) p.remove(legacyKey)   // 迁移完成，清除旧字段
        }
    }

    /** 新增；name 为空时用 key 前 8 位作展示名。key 重复返回失败。 */
    suspend fun add(name: String, baseUrl: String, apiKey: String, type: String): Boolean {
        if (apiKey.isBlank()) return false
        val cur = current()
        if (cur.any { it.apiKey == apiKey }) {
            AppLog.w(TAG, "新增 key 被拒绝：apiKey 已存在（name=$name）")
            return false
        }
        val t = if (type == ProviderKey.TYPE_ANTHROPIC) ProviderKey.TYPE_ANTHROPIC else ProviderKey.TYPE_GLM
        val pk = ProviderKey(
            id = apiKey.take(12),
            name = name.trim().ifBlank { apiKey.take(8) },
            baseUrl = baseUrl.trim().ifBlank {
                if (t == ProviderKey.TYPE_ANTHROPIC) ProviderKey.ANTHROPIC_BASE_URL else ProviderKey.GLM_BASE_URL
            },
            apiKey = apiKey,
            type = t
        )
        AppLog.i(TAG, "新增 key name=${pk.name} baseUrl=${pk.baseUrl} type=${pk.type}")
        save(cur + pk)
        return true
    }

    /** 整体更新指定 id 的条目。 */
    suspend fun update(pk: ProviderKey): Boolean {
        val cur = current()
        if (cur.none { it.id == pk.id }) {
            AppLog.w(TAG, "更新 key 失败：id 不存在（${pk.id}）")
            return false
        }
        AppLog.i(TAG, "更新 key name=${pk.name}")
        save(cur.map { if (it.id == pk.id) pk else it })
        return true
    }

    suspend fun remove(id: String) {
        AppLog.i(TAG, "删除 key $id")
        save(current().filterNot { it.id == id })
    }

    /** 标记 key 可用性；无变化时不写盘（避免每次查询都触发一次 DataStore 写）。 */
    suspend fun setAvailable(id: String, available: Boolean) {
        val cur = current()
        val target = cur.firstOrNull { it.id == id } ?: return
        if (target.available == available) return
        AppLog.i(TAG, "key 可用性变更 $id（${target.name}）→ $available")
        save(cur.map { if (it.id == id) it.copy(available = available) else it })
    }

    private fun decode(text: String): List<ProviderKey> =
        runCatching { json.decodeFromString(ListSerializer(ProviderKey.serializer()), text) }
            .onFailure { AppLog.w(TAG, "providers JSON 解析失败，回退默认 key", it) }
            .getOrDefault(emptyList())
            .ifEmpty { DefaultProviders.KEYS }
}
