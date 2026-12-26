package com.example.zhipuquota.data

import com.example.zhipuquota.AppLog
import com.example.zhipuquota.data.messages.MessageParam
import com.example.zhipuquota.data.messages.Usage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

private const val TAG = "ChatRepo"

/**
 * 会话持久化（JSON 文件版，离线环境无 Room/KSP 可用，见 design.md D2 修订记录）：
 * - sessions.json：全部会话元数据
 * - messages/<sessionId>.jsonl：每行一条消息（追加写）
 * 全部写操作经 Mutex 串行 + 原子替换（tmp+rename），个人 App 规模足够。
 */

@Serializable
data class SessionEntity(
    val id: String,
    val providerKeyId: String,
    val baseUrl: String,
    val model: String,
    val workspacePath: String? = null,   // 工作区绝对路径；null = 未绑定
    val title: String,
    val createdAt: Long,
    val pinned: Boolean = false,         // 置顶（默认 false，旧数据缺失字段回退到默认）
    val deletedAt: Long? = null,         // 回收站：null=正常，>0=软删时间戳；60 天后自动彻底删除
    val updatedAt: Long = 0L,            // 最近活动时间（消息落库刷新；0=旧数据，排序回退 createdAt）
    val turnActive: Boolean = false,     // 回合进行中标记：进程死亡后下次启动据此自动续跑
    val lastContextTokens: Long = 0      // 最近一轮请求 input_tokens（≈当前上下文大小；0=未知/旧数据）
) {
    /** 剩余保留天数（回收站展示用）；非回收站会话返回 null。 */
    val daysLeftInTrash: Int?
        get() = deletedAt?.let { ((it + TRASH_RETENTION_MS - System.currentTimeMillis()) / 86_400_000L).toInt() }

    companion object {
        /** 回收站保留时长：60 天。 */
        const val TRASH_RETENTION_MS: Long = 60L * 24 * 60 * 60 * 1000
    }
}

@Serializable
data class MessageEntity(
    val rowId: Long,
    val sessionId: String,
    val role: String,
    val contentJson: String,
    val usageJson: String? = null,
    /** 该条消息所属回合实际使用的模型（统计归属用；null=旧数据，回退会话当前模型）。 */
    val model: String? = null,
    val createdAt: Long
)

/** Token 用量明细行（天粒度，统计页聚合用）。 */
data class TokenUsageRow(
    val day: String,        // yyyy-MM-dd
    val model: String,
    val input: Long,
    val output: Long
)

/** 备份导入结果：zip 内会话总数 + 按 id 去重后实际新增数（同机重复导入 imported=0 属正常）。 */
data class ImportSummary(val sessionsInZip: Int, val imported: Int)

class ChatRepo(private val dir: File) {

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val sessionsFile get() = File(dir, "sessions.json")
    private val messagesDir get() = File(dir, "messages")

    private val _sessions = MutableStateFlow<List<SessionEntity>>(emptyList())
    /** 全部会话（含回收站，写后自动更新）。StateFlow 暴露当前值：冷启动可在 VM 构造时同步播种首帧。 */
    val sessions: StateFlow<List<SessionEntity>> = _sessions.asStateFlow()

    /** 活跃会话列表（不含回收站）。 */
    val activeSessions: Flow<List<SessionEntity>> = _sessions
        .asStateFlow().let { src ->
            kotlinx.coroutines.flow.flow {
                src.collect { all -> emit(all.filter { it.deletedAt == null }) }
            }
        }

    /** 回收站会话列表。 */
    val trashedSessions: Flow<List<SessionEntity>> = _sessions
        .asStateFlow().let { src ->
            kotlinx.coroutines.flow.flow {
                src.collect { all -> emit(all.filter { it.deletedAt != null }) }
            }
        }

    /** 首次访问时加载；目录由调用方（AppGraph）保证存在。 */
    private var loaded = false

    /** 启动时预热：从磁盘加载会话列表，并清理回收站中超 60 天的会话（真删）。 */
    suspend fun warmup() {
        ensureLoaded()
        val now = System.currentTimeMillis()
        val expired = _sessions.value.filter {
            it.deletedAt != null && now - it.deletedAt > SessionEntity.TRASH_RETENTION_MS
        }
        if (expired.isNotEmpty()) {
            AppLog.i(TAG, "清理回收站过期会话 ${expired.size} 个")
            expired.forEach { s ->
                runCatching { withContext(Dispatchers.IO) { msgFile(s.id).delete() } }
            }
            mutex.withLock {
                writeSessions(_sessions.value.filterNot { it.id in expired.map { e -> e.id } })
            }
        }
    }

    private suspend fun ensureLoaded() {
        if (loaded) return
        mutex.withLock {
            if (loaded) return
            withContext(Dispatchers.IO) {
                _sessions.value = readSessions()
            }
            loaded = true
        }
    }

    private fun readSessions(): List<SessionEntity> =
        runCatching {
            sessionsFile.readText().let {
                json.decodeFromString(ListSerializer(SessionEntity.serializer()), it)
            }
        }.onFailure { AppLog.w(TAG, "sessions.json 读取失败，按空列表处理", it) }
            .getOrDefault(emptyList()).sortedSessions()

    /** 排序：置顶在前，其余按创建时间倒序。 */
    private fun List<SessionEntity>.sortedSessions() = sortedWith(
        compareByDescending<SessionEntity> { it.pinned }
            // 最近活动优先：有新问答的会话排到最前（updatedAt 未初始化的旧数据回退 createdAt）
            .thenByDescending { if (it.updatedAt > 0) it.updatedAt else it.createdAt }
    )

    private suspend fun writeSessions(list: List<SessionEntity>) {
        val sorted = list.sortedSessions()
        withContext(Dispatchers.IO) {
            val tmp = File(dir, "sessions.json.tmp")
            tmp.writeText(json.encodeToString(ListSerializer(SessionEntity.serializer()), sorted))
            if (!tmp.renameTo(sessionsFile)) {
                sessionsFile.delete()
                tmp.renameTo(sessionsFile)
            }
        }
        _sessions.value = sorted
    }

    private fun msgFile(sessionId: String) = File(messagesDir, "$sessionId.jsonl")

    suspend fun createSession(pk: ProviderKey, model: String, workspacePath: String?): SessionEntity {
        ensureLoaded()
        val s = SessionEntity(
            id = UUID.randomUUID().toString(),
            providerKeyId = pk.id,
            baseUrl = pk.baseUrl,
            model = model,
            workspacePath = workspacePath,
            title = "新会话",
            createdAt = System.currentTimeMillis()
        )
        AppLog.i(TAG, "新建会话 ${s.id} model=$model workspace=$workspacePath")
        mutex.withLock {
            writeSessions(listOf(s) + _sessions.value)   // 新会话在前
            withContext(Dispatchers.IO) { messagesDir.mkdirs() }
        }
        return s
    }

    suspend fun session(id: String): SessionEntity? {
        ensureLoaded()
        return _sessions.value.firstOrNull { it.id == id }
    }

    /** 软删除：移入回收站（保留全部消息文件，60 天内可恢复）。 */
    suspend fun deleteSession(id: String) {
        AppLog.i(TAG, "会话移入回收站 $id")
        updateSession(id) { it.copy(deletedAt = System.currentTimeMillis()) }
    }

    /** 恢复：从回收站移回会话列表。 */
    suspend fun restoreSession(id: String) {
        AppLog.i(TAG, "会话从回收站恢复 $id")
        updateSession(id) { it.copy(deletedAt = null) }
    }

    /** 彻底删除：消息文件 + 元数据（不可恢复）。 */
    suspend fun purgeSession(id: String) {
        AppLog.w(TAG, "彻底删除会话 $id（不可恢复）")
        ensureLoaded()
        mutex.withLock {
            writeSessions(_sessions.value.filterNot { it.id == id })
            withContext(Dispatchers.IO) { msgFile(id).delete() }
        }
    }

    private suspend fun updateSession(id: String, block: (SessionEntity) -> SessionEntity) {
        ensureLoaded()
        mutex.withLock {
            val list = _sessions.value.map { if (it.id == id) block(it) else it }
            writeSessions(list)
        }
    }

    suspend fun setWorkspace(id: String, path: String?) = updateSession(id) { it.copy(workspacePath = path) }
    suspend fun rename(id: String, title: String) = updateSession(id) { it.copy(title = title) }
    suspend fun setModel(id: String, model: String) = updateSession(id) { it.copy(model = model) }
    suspend fun setPinned(id: String, pinned: Boolean) = updateSession(id) { it.copy(pinned = pinned) }

    /** 回合进行中标记（进程死亡恢复用）：回合开始置 true、结束置 false。 */
    suspend fun setTurnActive(id: String, active: Boolean) =
        updateSession(id) { it.copy(turnActive = active) }

    /** 轻量消息判空：只看文件元数据，避免为判空全量解析 jsonl（启动清扫逐会话调用）。 */
    suspend fun hasMessages(sessionId: String): Boolean =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val f = msgFile(sessionId)
            f.exists() && f.length() > 0L
        }

    /** 记录本轮实际使用的 key（自动切换后回写，作为下轮粘性首选）。 */
    suspend fun setProviderKeyId(id: String, keyId: String) =
        updateSession(id) { it.copy(providerKeyId = keyId) }

    /** 回填最近一轮上下文 token（打开会话详情时补偿老数据，列表小圆环用）。 */
    suspend fun setLastContextTokens(id: String, tokens: Long) =
        updateSession(id) { it.copy(lastContextTokens = tokens) }

    /** 追加一条消息（MessageParam 序列化后存储）。[model]=该回合实际使用的模型（assistant 统计归属）。 */
    suspend fun append(
        sessionId: String, role: String, contentJson: String,
        usageJson: String? = null, model: String? = null
    ) {
        ensureLoaded()
        mutex.withLock {
            withContext(Dispatchers.IO) {
                messagesDir.mkdirs()
                val next = countLines(msgFile(sessionId))
                AppLog.d(TAG, "落库消息 session=$sessionId role=$role row=$next len=${contentJson.length}")
                val entity = MessageEntity(
                    rowId = next, sessionId = sessionId, role = role,
                    contentJson = contentJson, usageJson = usageJson, model = model,
                    createdAt = System.currentTimeMillis()
                )
                // 会话活动置顶：任一消息落库即刷新 updatedAt（writeSessions 内部按此重排）；
                // assistant 带用量时同步回填 lastContextTokens（上下文圆环数据源，会话列表零 IO 读取）
                val usage = if (role == "assistant" && usageJson != null)
                    runCatching { json.decodeFromString(Usage.serializer(), usageJson) }.getOrNull() else null
                val touched = _sessions.value.map {
                    if (it.id == sessionId) it.copy(
                        updatedAt = entity.createdAt,
                        lastContextTokens = usage?.inputTokens?.takeIf { t -> t > 0 }?.toLong()
                            ?: it.lastContextTokens
                    ) else it
                }
                msgFile(sessionId).appendText(
                    json.encodeToString(MessageEntity.serializer(), entity) + "\n"
                )
                writeSessions(touched)   // 刷 updatedAt + 重排（置顶 > 最近活动 > 其余）
            }
        }
    }

    /** 按 rowId 删除一条消息（上下文清空标记撤销用）：整文件重写；
     *  rowId = 写入时行号，append 恒以当前文件行数取号，删除后追加的行号仍与行位一致。 */
    suspend fun deleteMessage(sessionId: String, rowId: Long) {
        ensureLoaded()
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val f = msgFile(sessionId)
                if (!f.exists()) return@withContext
                val lines = f.readLines()
                if (rowId !in 0 until lines.size) return@withContext
                val kept = lines.filterIndexed { i, _ -> i.toLong() != rowId }
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.writeText(kept.joinToString("\n") + if (kept.isEmpty()) "" else "\n")
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
                AppLog.d(TAG, "删除消息 session=$sessionId row=$rowId 剩余=${kept.size}")
            }
        }
    }

    /** 消息快照（聊天界面打开/发送完成后重建渲染列表用）。 */
    suspend fun messagesSnapshot(sessionId: String): List<MessageEntity> {
        ensureLoaded()
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val f = msgFile(sessionId)
                if (!f.exists()) emptyList() else f.readLines().mapNotNull { line ->
                    runCatching { json.decodeFromString(MessageEntity.serializer(), line) }.getOrNull()
                }
            }
        }
    }

    /** 取回放历史：完整 MessageParam 列表（按存储顺序，保真回传用）。 */
    suspend fun historyParams(sessionId: String): List<MessageParam> =
        messagesSnapshot(sessionId).mapNotNull { row ->
            runCatching { json.decodeFromString(MessageParam.serializer(), row.contentJson) }.getOrNull()
        }

    /** 落库消息条数（发送侧裁剪日志用：压缩前后条数对比）。 */
    suspend fun historyCount(sessionId: String): Int = messagesSnapshot(sessionId).size

    /**
     * 搜索会话：标题或消息内容包含 query（不区分大小写）。
     * [inTrash]=true 搜回收站；返回 (会话, 命中摘要) 列表，摘要取首条命中行上下文。
     */
    suspend fun searchSessions(query: String, inTrash: Boolean): List<Pair<SessionEntity, String>> {
        ensureLoaded()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val pool = _sessions.value.filter { (it.deletedAt != null) == inTrash }
        return withContext(Dispatchers.IO) {
            pool.mapNotNull { s ->
                if (s.title.lowercase().contains(q)) {
                    return@mapNotNull s to "标题匹配"
                }
                val f = msgFile(s.id)
                if (!f.exists()) return@mapNotNull null
                val hit = f.useLines { lines ->
                    lines.firstNotNullOfOrNull { line ->
                        // 从消息 JSON 里找 query 的原文片段（contentJson 是转义 JSON，直接找 query 原文）
                        if (line.lowercase().contains(q)) {
                            // 截取 query 周边上下文：找到位置后取前后各 30 字符
                            val idx = line.lowercase().indexOf(q)
                            val from = (idx - 30).coerceAtLeast(0)
                            val to = (idx + q.length + 30).coerceAtMost(line.length)
                            line.substring(from, to).replace("\\n", " ")
                        } else null
                    }
                }
                hit?.let { s to it }
            }
        }
    }

    private fun countLines(f: File): Long {
        if (!f.exists()) return 0L
        return f.useLines { it.count().toLong() }
    }

    /**
     * Token 用量明细（统计页数据源）：扫描全部会话（含回收站）的 assistant 消息 usage，
     * 按天粒度返回 (日期, 模型, 输入, 输出) 行。input 为该请求全部输入（与 API 计费口径一致）。
     */
    suspend fun tokenUsageRows(): List<TokenUsageRow> = withContext(Dispatchers.IO) {
        ensureLoaded()
        val out = mutableListOf<TokenUsageRow>()
        val dayFmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        for (s in _sessions.value) {
            val f = msgFile(s.id)
            if (!f.exists()) continue
            f.useLines { lines ->
                for (line in lines) {
                    val e = runCatching { json.decodeFromString(MessageEntity.serializer(), line) }.getOrNull()
                        ?: continue
                    val u = e.usageJson?.let {
                        runCatching { json.decodeFromString(Usage.serializer(), it) }.getOrNull()
                    } ?: continue
                    out.add(
                        TokenUsageRow(
                            day = dayFmt.format(java.util.Date(e.createdAt)),
                            // 行级模型优先（回合当时实际用的），旧数据回退会话当前模型
                            model = e.model ?: s.model,
                            input = u.inputTokens.toLong(),
                            output = u.outputTokens.toLong()
                        )
                    )
                }
            }
        }
        out
    }

    /** 清空全部数据：所有会话元数据 + 消息文件（含回收站）。 */
    suspend fun wipeAll() {
        AppLog.w(TAG, "清空全部会话数据")
        ensureLoaded()
        mutex.withLock {
            withContext(Dispatchers.IO) {
                messagesDir.listFiles()?.forEach { it.delete() }
                sessionsFile.delete()
            }
            _sessions.value = emptyList()
        }
    }

    /**
     * 导出全部会话数据为 zip 写入输出流（SAF uri 的输出流）。
     */
    suspend fun exportTo(output: java.io.OutputStream, displayName: String = "backup.zip") = withContext(Dispatchers.IO) {
        ensureLoaded()
        AppLog.i(TAG, "导出备份 $displayName")
        var files = 0
        java.util.zip.ZipOutputStream(output.buffered()).use { zos ->
            // sessions.json（含回收站，全量）
            zos.putNextEntry(java.util.zip.ZipEntry("sessions.json"))
            sessionsFile.inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
            // 全部消息文件
            if (messagesDir.exists()) {
                messagesDir.listFiles()?.filter { it.isFile }?.forEach { f ->
                    zos.putNextEntry(java.util.zip.ZipEntry("messages/${f.name}"))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                    files++
                }
            }
        }
        AppLog.i(TAG, "导出完成：sessions.json + $files 个消息文件")
    }

    /**
     * 从 zip 备份恢复：解压覆盖 sessions.json 与 messages/（合并策略：会话按 id 去重，保留现有）。
     * 同机导出后立即导入 → 全部 id 已存在 → imported=0 属正常（返回 zip 总数供 UI 区分话术）。
     */
    suspend fun importFrom(zip: File): ImportSummary = withContext(Dispatchers.IO) {
        ensureLoaded()
        val existing = readSessions().associateBy { it.id }.toMutableMap()
        var inZip = 0
        var imported = 0
        var msgsRestored = 0
        var entries = 0
        AppLog.i(TAG, "开始导入备份：${zip.name} ${zip.length()} 字节")
        java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { zis ->
            var entry = zis.nextEntry
            messagesDir.mkdirs()
            val tsFmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            while (entry != null) {
                entries++
                when {
                    entry.name == "sessions.json" -> {
                        val text = zis.readBytes().toString(Charsets.UTF_8)
                        AppLog.d(TAG, "备份条目 sessions.json：${text.length} 字符")
                        val list = runCatching {
                            json.decodeFromString(ListSerializer(SessionEntity.serializer()), text)
                        }.onFailure { AppLog.w(TAG, "备份 sessions.json 解析失败：${it.message}") }
                            .getOrDefault(emptyList())
                        inZip = list.size
                        var dupCount = 0
                        list.forEach { s ->
                            // 逐会话明细：是什么（标题/模型/时间/状态）+ 去向（新增/跳过）
                            val meta = "「${s.title.take(20)}」 id=${s.id.take(8)} model=${s.model}" +
                                " 创建=${tsFmt.format(java.util.Date(s.createdAt))}" +
                                (if (s.updatedAt > 0) " 最近=${tsFmt.format(java.util.Date(s.updatedAt))}" else "") +
                                (if (s.pinned) " 置顶" else "") +
                                (if (s.deletedAt != null) " 回收站" else "") +
                                (if (s.turnActive) " 回合中" else "")
                            if (s.id in existing) {
                                dupCount++
                                AppLog.d(TAG, "[导入] 跳过(本机已存在) $meta")
                            } else {
                                existing[s.id] = s; imported++
                                AppLog.d(TAG, "[导入] 新增 $meta")
                            }
                        }
                        AppLog.i(TAG, "备份解析：zip 会话 $inZip 个，重复跳过 $dupCount 个，新增 $imported 个")
                    }
                    entry.name.startsWith("messages/") && !entry.isDirectory -> {
                        val name = entry.name.removePrefix("messages/")
                        // 只解压恢复进来的会话的消息文件，且不覆盖已有
                        val sid = name.substringBefore(".jsonl", "")
                        when {
                            sid.isEmpty() || sid !in existing ->
                                AppLog.d(TAG, "[导入] 消息跳过(会话不在恢复范围) $name")
                            msgFile(sid).exists() ->
                                AppLog.d(TAG, "[导入] 消息跳过(本机已存在) ${sid.take(8)}.jsonl")
                            else -> {
                                val bytes = msgFile(sid).outputStream().use { zis.copyTo(it) }
                                msgsRestored++
                                AppLog.d(TAG, "[导入] 消息恢复 ${sid.take(8)}.jsonl ← $bytes 字节")
                            }
                        }
                    }
                    // zip 里出现不认识的条目（异常备份/他工具生成）→ 告警便于排查
                    !entry.isDirectory -> AppLog.w(TAG, "备份忽略未知条目：${entry.name}")
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        mutex.withLock { writeSessions(existing.values.toList()) }
        AppLog.i(TAG, "备份导入完成：zip 条目 $entries 个（会话 $inZip / 新增 $imported），消息文件恢复 $msgsRestored 个")
        ImportSummary(inZip, imported)
    }
}
