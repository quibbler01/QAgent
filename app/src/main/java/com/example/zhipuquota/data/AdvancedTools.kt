package com.example.zhipuquota.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.example.zhipuquota.data.messages.ToolDef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.coroutines.resume

/**
 * 第二批端侧工具：日历 / 联系人 / 音量与勿扰 / 拍照 / 语音输入 / PDF 渲染。
 * 权限策略：危险权限（日历、联系人）由 MainActivity 启动时成组申请，
 * 工具执行时二次校验——缺权限返回引导性错误（模型转告用户），绝不崩溃。
 */

// ---------------- 权限校验辅助 ----------------

// ---------------- 拍照 / 语音：Activity 结果桥 ----------------

/** 相机拍照桥：工具发起 → MainActivity（前台时立即/否则 onResume）拉起系统相机 → 回传 MediaStore uri。 */
object PhotoCapture {
    private var cont: kotlinx.coroutines.CancellableContinuation<android.net.Uri?>? = null
    private var pending: android.net.Uri? = null
    // 本次拍照目标 uri：capture 时记录、deliver 成功时回传。
    // 不能挪用 pending（仅表达「后台待派发」，dispatchPending 派发前即清空，deliver 时必为 null）
    private var requestUri: android.net.Uri? = null
    var dispatcher: ((android.net.Uri) -> Unit)? = null   // MainActivity 注入（主线程调用）

    /** 主线程调用。 */
    fun dispatchPending(launch: (android.net.Uri) -> Unit) {
        pending?.let { u -> pending = null; launch(u) }
    }

    suspend fun capture(uri: android.net.Uri): android.net.Uri? =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { c ->
                cont = c
                requestUri = uri
                val d = dispatcher
                if (d != null) d(uri)   // 前台：立即拉起
                else pending = uri      // 后台：挂起，等 onResume 派发
                c.invokeOnCancellation {
                    if (pending == uri) pending = null
                    if (requestUri == uri) requestUri = null
                }
            }
        }

    /** 相机结果回传（主线程）。 */
    fun deliver(ok: Boolean) {
        val c = cont
        cont = null
        val uri = if (ok) requestUri else null
        requestUri = null
        if (!ok) pending = null
        c?.resume(uri) { }
    }
}

/** 语音识别桥：同拍照模式。 */
object SpeechCapture {
    private var cont: kotlinx.coroutines.CancellableContinuation<Intent?>? = null
    private var pending: Intent? = null
    var dispatcher: ((Intent) -> Unit)? = null

    fun dispatchPending(launch: (Intent) -> Unit) {
        pending?.let { i -> pending = null; launch(i) }
    }

    suspend fun capture(intent: Intent): Intent? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { c ->
            cont = c
            val d = dispatcher
            if (d != null) d(intent) else pending = intent
            c.invokeOnCancellation { if (pending == intent) pending = null }
        }
    }

    fun deliver(data: Intent?) {
        val c = cont
        cont = null
        c?.resume(data) { }
    }
}

// ---------------- 日历 ----------------

/** 查询日程：默认未来 14 天；可选过去天数或显式起止时间，按标题关键词过滤。 */
class CalendarQueryTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "calendar_query",
        "查询日历日程（默认未来 14 天；查历史或全部用 days_back / begin_time+end_time，" +
            "按标题关键词过滤）。需要日历权限",
        schema(
            "keyword" to "可选，标题关键词",
            "days" to "可选，查询未来天数（默认 14，最大 3650）",
            "days_back" to "可选，查询过去天数（默认 0=不含过去；与 days 组合成窗口）",
            "begin_time" to "可选，范围起点 yyyy-MM-dd HH:mm（提供后忽略 days/days_back；查全部可给 1970-01-01 00:00）",
            "end_time" to "可选，范围终点 yyyy-MM-dd HH:mm（缺省=未来 10 年）"
        )
    )
    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        val granted = ToolPermissionGate.request(
            appContext, arrayOf(android.Manifest.permission.READ_CALENDAR)
        )
        if (granted?.get(android.Manifest.permission.READ_CALENDAR) != true) {
            return ToolResult.err("缺少日历读取权限。请在系统设置 → 应用 → 权限中允许日历后重试")
        }
        val keyword = input["keyword"]?.jsonPrimitive?.content?.trim()
        val now = System.currentTimeMillis()
        val rangeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val beginStr = input["begin_time"]?.jsonPrimitive?.content?.trim()
        val endStr = input["end_time"]?.jsonPrimitive?.content?.trim()
        // 时间窗两模式：显式起止（begin 缺省=最早、end 缺省=未来 10 年）；否则 days_back+days 自 now 起算
        val start: Long
        val end: Long
        val windowDesc: String
        if (!beginStr.isNullOrBlank() || !endStr.isNullOrBlank()) {
            start = if (beginStr.isNullOrBlank()) 0L
            else runCatching { rangeFmt.parse(beginStr)?.time }.getOrNull()
                ?: return ToolResult.err("begin_time 格式应为 yyyy-MM-dd HH:mm")
            end = if (endStr.isNullOrBlank()) now + 3650L * 86_400_000L
            else runCatching { rangeFmt.parse(endStr)?.time }.getOrNull()
                ?: return ToolResult.err("end_time 格式应为 yyyy-MM-dd HH:mm")
            windowDesc = "$beginStr ~ $endStr"
        } else {
            val days = (input["days"]?.jsonPrimitive?.content?.toIntOrNull() ?: 14).coerceIn(1, 3650)
            val daysBack = (input["days_back"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0).coerceIn(0, 3650)
            start = now - daysBack * 86_400_000L
            end = now + days * 86_400_000L
            windowDesc = if (daysBack > 0) "过去 $daysBack 天 ~ 未来 $days 天" else "未来 $days 天"
        }
        return try {
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
                .appendPath(start.toString()).appendPath(end.toString()).build()
            val proj = arrayOf(
                CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END, CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.ALL_DAY
            )
            val sel = if (!keyword.isNullOrBlank())
                "${CalendarContract.Instances.TITLE} LIKE ?" else null
            val args = if (!keyword.isNullOrBlank()) arrayOf("%$keyword%") else null
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
            val list = appContext.contentResolver.query(uri, proj, sel, args, "${CalendarContract.Instances.BEGIN} ASC")
                ?.use { c ->
                    val out = mutableListOf<String>()
                    while (c.moveToNext() && out.size < 100) {
                        val begin = c.getLong(1)
                        val endT = c.getLong(2)
                        val allDay = c.getInt(4) == 1
                        val time = if (allDay) "全天"
                        else "${fmt.format(begin)} ~ ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(endT)}"
                        out.add("${c.getString(0)}｜$time${c.getString(3)?.let { "｜$it" } ?: ""}")
                    }
                    out
                } ?: emptyList()
            if (list.isEmpty()) ToolResult.ok("$windowDesc 无匹配日程")
            else ToolResult.ok(
                "$windowDesc 匹配 ${list.size} 条日程" +
                    (if (list.size >= 100) "（达上限，仅显示前 100 条，可加关键词或缩小时间范围）" else "") +
                    "：\n" + list.joinToString("\n")
            )
        } catch (e: Exception) {
            ToolResult.err("日历查询失败: ${e.message}")
        }
    }
}

/** 插入日程：标题 + 开始时间（yyyy-MM-dd HH:mm）+ 时长分钟。 */
class CalendarInsertTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "calendar_insert",
        "新建日历日程。需要日历权限。begin_time 格式 yyyy-MM-dd HH:mm",
        schema(
            "title" to "日程标题",
            "begin_time" to "开始时间，格式 yyyy-MM-dd HH:mm（如 2026-09-10 14:00）",
            "duration_minutes" to "可选，时长分钟（默认 60）",
            "location" to "可选，地点"
        )
    )
    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        val granted = ToolPermissionGate.request(
            appContext,
            arrayOf(
                android.Manifest.permission.WRITE_CALENDAR,
                android.Manifest.permission.READ_CALENDAR
            )
        )
        if (granted?.get(android.Manifest.permission.WRITE_CALENDAR) != true) {
            return ToolResult.err("缺少日历写入权限。请在系统设置 → 应用 → 权限中允许日历后重试")
        }
        val title = input["title"]?.jsonPrimitive?.content?.trim() ?: return ToolResult.err("缺少 title")
        if (title.isEmpty()) return ToolResult.err("标题为空")
        val beginStr = input["begin_time"]?.jsonPrimitive?.content?.trim()
            ?: return ToolResult.err("缺少 begin_time")
        val begin = try {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).parse(beginStr)?.time
        } catch (e: Exception) { null } ?: return ToolResult.err("begin_time 格式应为 yyyy-MM-dd HH:mm")
        val duration = (input["duration_minutes"]?.jsonPrimitive?.content?.toLongOrNull() ?: 60L)
            .coerceIn(5, 24 * 60L)
        val location = input["location"]?.jsonPrimitive?.content
        return try {
            val cr = appContext.contentResolver
            val calId = cr.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID),
                "${CalendarContract.Calendars.VISIBLE}=1", null, null
            )?.use { if (it.moveToFirst()) it.getLong(0) else null } ?: 1L
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calId)
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.DTSTART, begin)
                put(CalendarContract.Events.DTEND, begin + duration * 60_000)
                put(CalendarContract.Events.EVENT_TIMEZONE, java.util.TimeZone.getDefault().id)
                if (!location.isNullOrBlank()) put(CalendarContract.Events.EVENT_LOCATION, location)
            }
            val uri = cr.insert(CalendarContract.Events.CONTENT_URI, values)
                ?: return ToolResult.err("日程插入失败（无可用日历账户？）")
            ToolResult.ok("已创建日程「$title」$beginStr（$duration 分钟）${location?.let { " @$it" } ?: ""}")
        } catch (e: Exception) {
            ToolResult.err("日程创建失败: ${e.message}")
        }
    }
}

// ---------------- 联系人 ----------------

/** 按姓名关键词查联系人姓名与电话。 */
class ContactsQueryTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "contacts_query",
        "按姓名关键词查设备联系人（返回姓名与电话，最多 20 条）。需要联系人权限",
        schema("keyword" to "姓名关键词")
    )
    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        val granted = ToolPermissionGate.request(
            appContext, arrayOf(android.Manifest.permission.READ_CONTACTS)
        )
        if (granted?.get(android.Manifest.permission.READ_CONTACTS) != true) {
            return ToolResult.err("缺少联系人读取权限。请在系统设置 → 应用 → 权限中允许通讯录后重试")
        }
        val keyword = input["keyword"]?.jsonPrimitive?.content?.trim()
            ?: return ToolResult.err("缺少 keyword")
        if (keyword.isEmpty()) return ToolResult.err("关键词为空")
        return try {
            val list = appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$keyword%"),
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
            )?.use { c ->
                val out = mutableListOf<String>()
                while (c.moveToNext() && out.size < 20) {
                    out.add("${c.getString(0)}：${c.getString(1)}")
                }
                out
            } ?: emptyList()
            if (list.isEmpty()) ToolResult.ok("无匹配「$keyword」的联系人")
            else ToolResult.ok("找到 ${list.size} 条：\n" + list.joinToString("\n"))
        } catch (e: Exception) {
            ToolResult.err("联系人查询失败: ${e.message}")
        }
    }
}

// ---------------- 音量 / 勿扰 ----------------

/** 查询/设置媒体、铃声、闹钟音量（0-100）。 */
class SetVolumeTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "set_volume",
        "查询或设置音量（0-100）。stream 可选 music（默认）/ring/alarm/notification；" +
            "不传 value 即查询当前音量",
        schema(
            "stream" to "可选：music（默认）/ring/alarm/notification",
            "value" to "可选，目标音量 0-100（不传=查询）"
        )
    )
    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            ?: return ToolResult.err("音频服务不可用")
        val stream = when (input["stream"]?.jsonPrimitive?.content?.lowercase() ?: "music") {
            "music" -> android.media.AudioManager.STREAM_MUSIC
            "ring" -> android.media.AudioManager.STREAM_RING
            "alarm" -> android.media.AudioManager.STREAM_ALARM
            "notification" -> android.media.AudioManager.STREAM_NOTIFICATION
            else -> return ToolResult.err("stream 可选 music/ring/alarm/notification")
        }
        val value = input["value"]?.jsonPrimitive?.content?.toIntOrNull()
        if (value == null) {
            val cur = am.getStreamVolume(stream)
            val max = am.getStreamMaxVolume(stream)
            return ToolResult.ok("当前音量 $cur/$max（${cur * 100 / max}%）")
        }
        if (value !in 0..100) return ToolResult.err("value 应在 0-100")
        val target = value * am.getStreamMaxVolume(stream) / 100
        return try {
            am.setStreamVolume(stream, target, 0)
            ToolResult.ok("已设置音量 ${value}%（$target/${am.getStreamMaxVolume(stream)}）")
        } catch (e: Exception) {
            ToolResult.err("设置失败（勿扰模式可能限制铃声流）: ${e.message}")
        }
    }
}

/** 查询/切换勿扰模式（需要免打扰访问授权，未授权时自动打开授权页）。 */
class DndTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "dnd",
        "查询或切换勿扰模式。action: get（默认）/ on / off。" +
            "首次切换需要用户授权免打扰访问（会自动打开系统授权页）",
        schema("action" to "可选：get（默认）/ on / off")
    )
    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            ?: return ToolResult.err("通知服务不可用")
        val action = input["action"]?.jsonPrimitive?.content?.lowercase() ?: "get"
        val stateDesc = when (nm.currentInterruptionFilter) {
            android.app.NotificationManager.INTERRUPTION_FILTER_ALL -> "关闭（全部可打扰）"
            android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "仅优先打扰"
            android.app.NotificationManager.INTERRUPTION_FILTER_NONE -> "完全静音"
            android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS -> "仅闹钟"
            else -> "未知(${nm.currentInterruptionFilter})"
        }
        when (action) {
            "get" -> return ToolResult.ok("勿扰模式：$stateDesc")
            "on", "off" -> Unit
            else -> return ToolResult.err("action 可选 get/on/off")
        }
        if (!nm.isNotificationPolicyAccessGranted) {
            // 引导授权：打开系统免打扰访问页（一次授权长期有效）
            try {
                appContext.startActivity(
                    Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) { /* 打不开就纯文字引导 */ }
            return ToolResult.err(
                "切换勿扰需要「免打扰访问」授权。已为你打开系统授权页：找到本应用并允许后，重新发起本次操作"
            )
        }
        nm.setInterruptionFilter(
            if (action == "on") android.app.NotificationManager.INTERRUPTION_FILTER_NONE
            else android.app.NotificationManager.INTERRUPTION_FILTER_ALL
        )
        return ToolResult.ok(if (action == "on") "勿扰模式已开启" else "勿扰模式已关闭")
    }
}

// ---------------- 拍照 / 语音输入 ----------------

/** 调系统相机拍一张照片（需要应用在前台，由用户按下快门）。已绑定工作区存工作区，否则存系统图库。 */
class TakePhotoTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "take_photo",
        "调起系统相机拍一张照片（需要用户配合拍摄，应用需在前台）。" +
            "已绑定工作区→保存到工作区；未绑定→保存到系统图库 Pictures/Q Agent",
        schema("path" to "可选，保存路径（仅绑定工作区时生效，默认 photos/拍照时间.jpg；未绑定工作区时固定存系统图库）")
    )
    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        return executeWithCtx(appContext, input, ctx.workspaceRoot)
    }

    private fun executeWithCtx(appContext: android.content.Context, input: JsonObject, workspaceRoot: File?): ToolResult {
        val name = "photo_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
            .format(java.util.Date())}.jpg"
        val pathEl = input["path"]?.jsonPrimitive?.content?.trim()
        val root = workspaceRoot

        // 相机输出走 MediaStore 标准通道：绑定了工作区 → 拍完拷回工作区再删条目；
        // 未绑定 → 条目直接建在图库 Pictures/Q Agent（API 29+ 用 RELATIVE_PATH + IS_PENDING，
        // 拍完公布挂起即入相册，无需拷贝；更老系统退化为默认相册位置）
        val toGallery = root == null
        val api29 = android.os.Build.VERSION.SDK_INT >= 29
        val mediaUri = appContext.contentResolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (toGallery && api29) {
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "${android.os.Environment.DIRECTORY_PICTURES}/Q Agent"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
        ) ?: return ToolResult.err("无法创建相机输出目标")

        val mediaUriResult = kotlinx.coroutines.runBlocking {
            withTimeoutOrNull(90_000) { PhotoCapture.capture(mediaUri) }
        }
        return try {
            if (mediaUriResult == null) {
                runCatching { appContext.contentResolver.delete(mediaUri, null, null) }
                return ToolResult.err("拍照未完成（超时或用户取消；应用需在前台）")
            }
            if (toGallery) {
                if (api29) appContext.contentResolver.update(
                    mediaUri,
                    ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                    null, null
                )
                // 模型查看副本：uri → 缓存临时文件 → 缩放 ≤1568（makeModelViewCopy 只认文件）
                val tmp = File(appContext.cacheDir, name)
                val view = runCatching {
                    appContext.contentResolver.openInputStream(mediaUri)?.use { ins ->
                        tmp.outputStream().use { ins.copyTo(it) }
                    }
                    tmp.takeIf { it.isFile }
                }.getOrNull()
                val scaled = view?.let { makeModelViewCopy(appContext, it) }
                view?.delete()
                val where = if (api29) "${android.os.Environment.DIRECTORY_PICTURES}/Q Agent" else "系统图库默认相册"
                ToolResult(
                    "已拍摄并保存到$where/$name",
                    image = scaled?.let { ToolResult.ImagePayload(it, "image/jpeg") }
                )
            } else {
                // 工作区分支（注册表沙箱已把 path 解析为绝对路径；未传默认 photos/）
                val dest = if (!pathEl.isNullOrBlank()) File(pathEl) else File(root, "photos/$name")
                dest.parentFile?.mkdirs()
                val copied = runCatching {
                    appContext.contentResolver.openInputStream(mediaUri)?.use { ins ->
                        dest.outputStream().use { ins.copyTo(it) }
                    }
                    dest.isFile && dest.length() > 0
                }.getOrDefault(false)
                runCatching { appContext.contentResolver.delete(mediaUri, null, null) }
                if (copied) {
                    // 拍好的照片随 tool_result 回给模型（缩放 ≤1568 副本，发消息时转 base64）
                    val scaled = makeModelViewCopy(appContext, dest)
                    ToolResult(
                        "已拍摄并保存 → ${dest.path}（${dest.length()} 字节）",
                        image = scaled?.let { ToolResult.ImagePayload(it, "image/jpeg") }
                    )
                } else ToolResult.err("照片拷贝失败")
            }
        } catch (e: Exception) {
            runCatching { appContext.contentResolver.delete(mediaUri, null, null) }
            ToolResult.err("保存失败: ${e.message}")
        }
    }

    /** 生成模型查看用的缩放副本（长边 ≤1568 JPEG，落应用缓存目录）；原图不动。 */
    private fun makeModelViewCopy(appContext: android.content.Context, src: File): File? = runCatching {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(src.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1568) sample *= 2
        val bmp = android.graphics.BitmapFactory.decodeFile(
            src.absolutePath, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null
        val scaled = if (maxOf(bmp.width, bmp.height) > 1568) {
            val sc = 1568f / maxOf(bmp.width, bmp.height)
            android.graphics.Bitmap.createScaledBitmap(
                bmp, (bmp.width * sc).toInt().coerceAtLeast(1), (bmp.height * sc).toInt().coerceAtLeast(1), true
            ).also { if (it !== bmp) bmp.recycle() }
        } else bmp
        val out = File(appContext.cacheDir, "model_view_${src.name}")
        out.outputStream().use { scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }
        if (scaled !== bmp) scaled.recycle()
        bmp.recycle()
        out
    }.getOrNull()
}

/** 语音输入：调系统语音识别，返回识别文本（需要应用在前台，由用户说话）。 */
class SpeechInputTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "speech_input",
        "调起系统语音识别，把用户说的话转成文本返回（需要用户配合说话，应用需在前台；设备需有语音服务）",
        schema("prompt" to "可选，识别界面的提示语")
    )
    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        val prompt = input["prompt"]?.jsonPrimitive?.content ?: "请说话"
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, prompt)
        }
        val result = kotlinx.coroutines.runBlocking {
            withTimeoutOrNull(90_000) { SpeechCapture.capture(intent) }
        }
        if (result == null) {
            return ToolResult.err("语音识别未完成（超时、取消或应用不在前台）")
        }
        val text = result
            .getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
        return if (text.isNullOrBlank()) ToolResult.err("未识别到内容")
        else ToolResult.ok("识别结果：$text")
    }
}

// ---------------- PDF 渲染 ----------------

/** PDF 页渲染为 png（框架 PdfRenderer 内置实现）：模型读不了二进制，但用户可查看图片。 */
class PdfRenderTool : WorkspaceTool {
    override val def = ToolDef(
        "pdf_render",
        "把 PDF 指定页渲染成 png 图片保存到工作区（如 pages 第1页、out_dir pdf_pages/），" +
            "返回页数与输出文件列表。注意：模型无法查看图片内容",
        schema(
            "path" to "工作区 PDF 路径",
            "pages" to "可选，页码选择（从 1 起，如 1 或 1,3-5；默认第 1 页，最多 10 页）",
            "out_dir" to "可选，输出目录（默认 pdf 同目录下 pdf_pages/）"
        )
    )
    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val pathEl = input["path"]?.jsonPrimitive?.content ?: return ToolResult.err("缺少 path")
        val f = File(pathEl)
        if (!f.isFile) return ToolResult.err("文件不存在: $pathEl")
        val pagesSpec = input["pages"]?.jsonPrimitive?.content?.trim() ?: "1"
        val outDirEl = input["out_dir"]?.jsonPrimitive?.content?.trim()
        val outDir = if (outDirEl.isNullOrBlank()) File(f.parentFile, "pdf_pages") else File(outDirEl)

        return try {
            android.os.ParcelFileDescriptor.open(f, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                android.graphics.pdf.PdfRenderer(pfd).use { renderer ->
                    val total = renderer.pageCount
                    // 解析页码：1 / 1,3-5
                    val wanted = linkedSetOf<Int>()
                    pagesSpec.split(',', '，').forEach { seg ->
                        val t = seg.trim()
                        when {
                            t.isEmpty() -> Unit
                            t.contains('-') -> {
                                val (a, b) = t.split('-').map { it.trim().toIntOrNull() ?: 0 }
                                for (p in a..b) if (p in 1..total) wanted.add(p - 1)
                            }
                            else -> (t.toIntOrNull() ?: 0).let { p -> if (p in 1..total) wanted.add(p - 1) }
                        }
                    }
                    if (wanted.isEmpty()) return ToolResult.err("页码无效：共 $total 页，请给 1~$total")
                    val limited = wanted.take(10)
                    outDir.mkdirs()
                    val files = mutableListOf<String>()
                    for (idx in limited) {
                        renderer.openPage(idx).use { page ->
                            val bmp = Bitmap.createBitmap(page.width * 2, page.height * 2, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            page.render(bmp, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val outFile = File(outDir, "page_%02d.png".format(idx + 1))
                            outFile.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 90, it) }
                            bmp.recycle()
                            files.add(outFile.path)
                        }
                    }
                    ToolResult.ok(
                        "PDF 共 $total 页，已渲染 ${files.size} 页 → ${outDir.path}：\n" +
                            files.joinToString("\n")
                    )
                }
            }
        } catch (e: SecurityException) {
            ToolResult.err("PDF 打开受限（可能加了密码）: ${e.message}")
        } catch (e: Exception) {
            ToolResult.err("PDF 渲染失败（可能不是合法 PDF）: ${e.message}")
        }
    }
}
