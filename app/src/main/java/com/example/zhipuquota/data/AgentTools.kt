package com.example.zhipuquota.data

import com.example.zhipuquota.AppGraph
import com.example.zhipuquota.AppLog
import com.example.zhipuquota.data.messages.ToolDef
import com.example.zhipuquota.schedule.ScheduleAlarm
import com.example.zhipuquota.schedule.ScheduleStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 主动性域工具：定时 agent 任务、读通知、媒体控制（screen_time/navigate 亦在本文件）。 */

/**
 * notify_read：读取本应用抓到的最近系统通知（需「通知使用权」授权）。
 * 通知内容由 NotifyListenerService 后台持续收集，工具只做快照读取。
 */
class NotifyReadTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "notify_read",
        "读取设备上最近收到的系统通知（App 名/标题/内容/时间）。用户问「刚才谁找我」「错过了什么通知」时用",
        schema(
            "count" to "可选，读取条数（默认 10，最大 50）",
            "app" to "可选，按应用名或包名过滤（如「微信」）"
        )
    )

    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        if (!com.example.zhipuquota.notify.NotifyListenerService.hasAccess(appContext)) {
            return ToolResult.err(
                "尚未授权「通知使用权」。请引导用户：设置 → 特殊应用权限 → 通知使用权 → 允许本应用（应用设置页也可跳转）"
            )
        }
        val count = (input["count"]?.jsonPrimitive?.content?.toIntOrNull() ?: 10).coerceIn(1, 50)
        val appFilter = input["app"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        val entries = com.example.zhipuquota.notify.NotifyListenerService.Ring.snapshot(count, appFilter)
        if (entries.isEmpty()) {
            return ToolResult.ok(
                if (appFilter != null) "没有「$appFilter」相关通知（仅统计授权后收到的通知）"
                else "授权后还没有收到任何通知"
            )
        }
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        val body = entries.joinToString("\n") {
            "${it.appLabel}｜${fmt.format(java.util.Date(it.postedAt))}｜${it.title}｜${it.text.take(80)}"
        }
        return ToolResult.ok("最近 ${entries.size} 条通知：\n$body")
    }
}

/**
 * media_control：控制当前媒体播放（播放/暂停/上一首/下一首/音量）。
 * 走媒体按键事件广播，无需特殊权限；部分播放器可能不响应。
 */
class MediaControlTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "media_control",
        "控制当前正在播放的音乐/视频：播放/暂停、上一首/下一首、调音量。用户说「暂停音乐」「下一首」「大声一点」时用",
        schema(
            "action" to "play_pause | next | prev | volume_up | volume_down | mute"
        )
    )

    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        val action = input["action"]?.jsonPrimitive?.content?.trim()?.lowercase()
            ?: return ToolResult.err("缺少 action")
        val am = appContext.getSystemService(android.content.Context.AUDIO_SERVICE)
            as? android.media.AudioManager ?: return ToolResult.err("音频服务不可用")
        return when (action) {
            "play_pause", "next", "prev" -> {
                val code = when (action) {
                    "next" -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                    "prev" -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    else -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
                ToolResult.ok(
                    when (action) {
                        "next" -> "已发送「下一首」"
                        "prev" -> "已发送「上一首」"
                        else -> "已发送「播放/暂停」"
                    }
                )
            }
            "volume_up" -> { am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, 0); ToolResult.ok("音量已调大（当前 ${am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)}）") }
            "volume_down" -> { am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, 0); ToolResult.ok("音量已调小（当前 ${am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)}）") }
            "mute" -> { am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, 0); ToolResult.ok("已静音媒体音量") }
            else -> ToolResult.err("不支持的 action：$action（可选 play_pause/next/prev/volume_up/volume_down/mute）")
        }
    }
}

/**
 * screen_time：应用使用时长统计（需「使用情况访问」特殊权限）。
 * UsageStatsManager 按天查询，聚合各应用前台时长排序输出。
 */
class ScreenTimeTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "screen_time",
        "查询应用使用时长（今天/指定日期，各 App 前台时间排行）。用户问「我今天刷了多久」「屏幕使用时间」时用",
        schema(
            "date" to "可选，yyyy-MM-dd（默认今天）",
            "top" to "可选，返回前 N 个应用（默认 10）"
        )
    )

    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        // 特殊权限检查（AppOps）：未授权时给引导，不阻塞
        val appOps = appContext.getSystemService(android.content.Context.APP_OPS_SERVICE)
            as? android.app.AppOpsManager
        val uid = android.os.Process.myUid()
        val mode = appOps?.checkOpNoThrow(
            android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, uid, appContext.packageName
        )
        if (mode != android.app.AppOpsManager.MODE_ALLOWED) {
            return ToolResult.err(
                "尚未授权「使用情况访问」。请引导用户：设置 → 特殊应用权限 → 使用情况访问 → 允许本应用（应用设置页可跳转）"
            )
        }
        val dateStr = input["date"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        val top = (input["top"]?.jsonPrimitive?.content?.toIntOrNull() ?: 10).coerceIn(1, 30)
        val dayStart = if (dateStr != null) {
            runCatching {
                java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { isLenient = false }
                    .parse(dateStr)!!.time
            }.getOrNull() ?: return ToolResult.err("date 格式应为 yyyy-MM-dd，如 2026-09-09")
        } else {
            java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis
        }
        val dayEnd = dayStart + 86_400_000L
        // 未来校验比 dayStart（当天 00:00）：比 dayEnd 会把「今天」也拒掉（今天 24:00 恒在未来）
        if (dayStart > System.currentTimeMillis() + 60_000L) {
            return ToolResult.err("不能查询未来日期")
        }
        val usm = appContext.getSystemService(android.content.Context.USAGE_STATS_SERVICE)
            as? android.app.usage.UsageStatsManager ?: return ToolResult.err("用量统计服务不可用")
        val usage = usm.queryUsageStats(
            android.app.usage.UsageStatsManager.INTERVAL_BEST, dayStart, dayEnd
        ) ?: return ToolResult.ok("该日期无使用数据")
        // 按 packageName 聚合（系统可能返回多个分段）
        val byPkg = LinkedHashMap<String, Long>()
        for (u in usage) {
            if (u.totalTimeInForeground <= 0) continue
            byPkg[u.packageName] = (byPkg[u.packageName] ?: 0L) + u.totalTimeInForeground
        }
        if (byPkg.isEmpty()) return ToolResult.ok("该日期无前台使用记录")
        val pm = appContext.packageManager
        val ranked = byPkg.entries.sortedByDescending { it.value }.take(top)
        fun fmt(ms: Long): String {
            val min = ms / 60_000
            return if (min >= 60) "${min / 60}小时${min % 60}分" else "${min}分钟"
        }
        val body = ranked.joinToString("\n") { (pkg, ms) ->
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }
                .getOrDefault(pkg)
            "$label｜${fmt(ms)}"
        }
        val total = byPkg.values.sum()
        return ToolResult.ok(
            "${if (dateStr != null) dateStr else "今天"} 共 ${byPkg.size} 个应用有前台使用，合计 ${fmt(total)}。前 ${ranked.size} 名：\n$body"
        )
    }
}

/**
 * navigate_to：打开地图搜索地点/定位坐标，支持指定地图（高德/百度/谷歌）。
 * 跳转链：指定 App → 该家 scheme(setPackage 精确投递) → 未装则该家网页版；
 * 自动模式 → 系统 geo:（有多个响应者弹选择器）→ 失败按已装地图(高德→百度)→ 网页兜底。
 * 坐标自动换算目标图坐标系（WGS84→GCJ-02/BD-09），避免国内地图标注偏移。
 */
class NavigateTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "navigate_to",
        "打开地图应用搜索地点或定位坐标，可指定用哪个地图。用户说「导航去公司」「看看外滩在哪」" +
            "「用高德/百度/谷歌地图打开哈佛大学」时用。query 与坐标二选一",
        schema(
            "query" to "可选，地点名或地址（如「人民广场」「哈佛大学」）",
            "lat" to "可选，纬度（与 lng 一起用，WGS84 坐标会自动换算）",
            "lng" to "可选，经度",
            "label" to "可选，坐标点的显示名称",
            "app" to "可选，指定地图：amap=高德 / baidu=百度 / google=谷歌；缺省自动" +
                "（系统地图选择 → 已装地图 → 网页版）",
            required = emptyList()
        )
    )

    private val src get() = com.example.zhipuquota.AppGraph.appContext?.packageName ?: "zhipuquota"

    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        val query = input["query"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        val lat = input["lat"]?.jsonPrimitive?.content?.toDoubleOrNull()
        val lng = input["lng"]?.jsonPrimitive?.content?.toDoubleOrNull()
        val label = input["label"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        val app = input["app"]?.jsonPrimitive?.content?.trim()?.lowercase()
            ?.takeIf { it in setOf("amap", "baidu", "google") }
        if (query == null && (lat == null || lng == null ||
                lat !in -90.0..90.0 || lng !in -180.0..180.0)
        ) return ToolResult.err("query 与 lat/lng 提供其一（坐标需合法）")
        val where = when {
            query != null -> "搜索「$query」"
            label != null -> "定位「$label」"
            else -> "定位坐标"
        }

        /** 尝试打开（可选精确到包名）；成功返回跳转方式描述，失败 null。 */
        fun open(uri: String, pkg: String? = null, via: String): String? = try {
            val intent = android.content.Intent(
                android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri)
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            pkg?.let { intent.setPackage(it) }
            appContext.startActivity(intent)
            via
        } catch (e: Exception) {
            null
        }

        val pm = appContext.packageManager
        fun installed(pkg: String) =
            runCatching { pm.getPackageInfo(pkg, 0); true }.getOrDefault(false)

        // 各家 App scheme（坐标换算到对应图坐标系）与网页兜底
        val target: Map<String, Pair<String, String>> = mapOf(   // app -> (scheme 基础, web URL)
            "amap" to (
                (if (query != null)
                    "amapuri://map/keyword?keyword=${android.net.Uri.encode(query)}&src=$src"
                else CoordTransform.wgs84ToGcj02(lng!!, lat!!).let { (gLng, gLat) ->
                    "amapuri://map/marker?lat=$gLat&lng=$gLng&name=${android.net.Uri.encode(label ?: "")}&src=$src"
                }) to
                    (if (query != null)
                        "https://uri.amap.com/search?keyword=${android.net.Uri.encode(query)}"
                    else CoordTransform.wgs84ToGcj02(lng!!, lat!!).let { (gLng, gLat) ->
                        "https://uri.amap.com/marker?position=$gLng,$gLat&name=${android.net.Uri.encode(label ?: "")}"
                    })
                ),
            "baidu" to (
                (if (query != null)
                    "bdapp://map/place/search?query=${android.net.Uri.encode(query)}&src=$src"
                else CoordTransform.wgs84ToGcj02(lng!!, lat!!)
                    .let { (gLng, gLat) -> CoordTransform.gcj02ToBd09(gLng, gLat) }
                    .let { (bLng, bLat) ->
                        "bdapp://map/marker?location=$bLat,$bLng&title=${android.net.Uri.encode(label ?: "")}" +
                            "&content=${android.net.Uri.encode(label ?: "")}&src=$src"
                    }) to
                    (if (query != null)
                        "https://map.baidu.com/search/${android.net.Uri.encode(query)}"
                    else CoordTransform.wgs84ToGcj02(lng!!, lat!!)
                        .let { (gLng, gLat) -> CoordTransform.gcj02ToBd09(gLng, gLat) }
                        .let { (bLng, bLat) ->
                            "https://api.map.baidu.com/marker?location=$bLat,$bLng&coord_type=bd09ll&output=html"
                        })
                ),
            "google" to (
                (if (query != null)
                    "geo:0,0?q=${android.net.Uri.encode(query)}"
                else
                    "geo:$lat,$lng?q=$lat,$lng" + (label?.let { android.net.Uri.encode("($it)") } ?: "")) to
                    "https://www.google.com/maps/search/?api=1&query=" +
                        android.net.Uri.encode(query ?: "$lat,$lng")
            )
        )

        val pkgOf = mapOf("amap" to "com.autonavi.minimap", "baidu" to "com.baidu.BaiduMap", "google" to "com.google.android.apps.maps")

        // 指定地图：scheme(精确包名) → 未装/失败 → 该家网页版
        if (app != null) {
            val (scheme, web) = target[app]!!
            open(scheme, pkgOf[app], appName(app))?.let {
                return ToolResult.ok("已用$it$where，如需导航请在地图内点「导航」")
            }
            open(web, via = "${appName(app)}网页版")?.let {
                return ToolResult.ok("未安装${appName(app)}，已打开其网页版$web")
            }
            return ToolResult.err("${appName(app)}的 App 与网页版均无法打开")
        }

        // 自动：系统 geo:（多地图时装了谁弹选择器）→ 按已装地图兜底 → 网页
        val geo = if (query != null)
            "geo:0,0?q=${android.net.Uri.encode(query)}"
        else
            "geo:$lat,$lng?q=$lat,$lng" + (label?.let { android.net.Uri.encode("($it)") } ?: "")
        open(geo, via = "地图")?.let { return ToolResult.ok("已打开$it$where，如需导航请在地图内点「导航」") }
        for (a in listOf("amap", "baidu")) {
            if (installed(pkgOf[a]!!)) {
                target[a]!!.first.let { scheme ->
                    open(scheme, pkgOf[a], appName(a))?.let {
                        return ToolResult.ok("已用$it$where，如需导航请在地图内点「导航」")
                    }
                }
            }
        }
        open(target["amap"]!!.second, via = "高德网页版")?.let { return ToolResult.ok("设备无地图应用，已打开$it") }
        return ToolResult.err("未找到可处理地图的应用（geo: 与高德/百度均无法响应），且网页版打开失败")
    }

    private fun appName(app: String) = when (app) {
        "amap" -> "高德地图"; "baidu" -> "百度地图"; "google" -> "谷歌地图"; else -> app
    }
}

/** 坐标系换算（纯函数可单测）：WGS84(GPS/Geocoder) → GCJ-02(高德/腾讯) → BD-09(百度)。 */
internal object CoordTransform {
    private const val A = 6378245.0
    private const val EE = 0.00669342162296594323

    /** 粗略中国域外判定（域外无 GCJ 偏移，原样返回）。 */
    fun outOfChina(lng: Double, lat: Double) =
        lng !in 72.004..137.8347 || lat !in 0.8293..55.8271

    /** WGS84 → GCJ-02，返回 (lng, lat)。 */
    fun wgs84ToGcj02(lng: Double, lat: Double): Pair<Double, Double> {
        if (outOfChina(lng, lat)) return lng to lat
        var dLat = offsetLat(lng - 105.0, lat - 35.0)
        var dLng = offsetLng(lng - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * Math.PI
        var magic = Math.sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = Math.sqrt(magic)
        dLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * Math.PI)
        dLng = (dLng * 180.0) / (A / sqrtMagic * Math.cos(radLat) * Math.PI)
        return lng + dLng to lat + dLat
    }

    /** GCJ-02 → BD-09，返回 (lng, lat)。 */
    fun gcj02ToBd09(lng: Double, lat: Double): Pair<Double, Double> {
        val z = Math.sqrt(lng * lng + lat * lat) + 0.00002 * Math.sin(lat * Math.PI * 3000.0 / 180.0)
        val theta = Math.atan2(lat, lng) + 0.000003 * Math.cos(lng * Math.PI * 3000.0 / 180.0)
        return z * Math.cos(theta) + 0.0065 to z * Math.sin(theta) + 0.006
    }

    private fun offsetLat(x: Double, y: Double): Double {
        var r = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x))
        r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        r += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0
        r += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320.0 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0
        return r
    }

    private fun offsetLng(x: Double, y: Double): Double {
        var r = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x))
        r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        r += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0
        r += (150.0 * Math.sin(x / 60.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0
        return r
    }
}

/**
 * agent_schedule：定时自动发起一个 agent 回合（add/list/cancel 单工具 action 参数）。
 * 到点由 ScheduleReceiver 以任务专属会话发起回合，完成后走既有通知链路。
 */
class AgentScheduleTool : WorkspaceTool {
    override val requiresWorkspace = false
    override val def = ToolDef(
        "agent_schedule",
        "定时自动发起一个 agent 回合：到点后台向模型发送 prompt 并执行（可联网/用工具），" +
            "结果进「定时·任务名」会话并弹完成通知。action=add 时 at_time 与 in_minutes 二选一；" +
            "repeat=daily/weekly/monthly 重复（weekly/monthly 配合 day 指定周几/几号）；list 列出全部任务；cancel 按标题取消",
        schema(
            "action" to "add（默认）| list | cancel",
            "title" to "add/cancel 用：任务名（cancel 按此精确匹配）",
            "prompt" to "add 用：到点要交给模型执行的内容（写清楚要做什么，如「查今天北京天气并总结」）",
            "at_time" to "可选，触发时刻 HH:mm（如 08:30，已过则明天）；与 in_minutes 二选一",
            "in_minutes" to "可选，多少分钟后触发（如 30）；与 at_time 二选一",
            "repeat" to "可选，daily=每天 / weekly=每周 / monthly=每月；缺省一次性",
            "day" to "可选，weekly 时周几（1=周一…7=周日）；monthly 时几号（1-31）"
        )
    )

    override fun execute(ctx: ToolContext, input: JsonObject): ToolResult {
        val appContext = ctx.appContext ?: return ToolResult.err("无应用上下文")
        val action = (input["action"]?.jsonPrimitive?.content ?: "add").trim().lowercase()
        return runBlocking { executeSuspend(appContext, action, input) }
    }

    private suspend fun executeSuspend(
        appContext: android.content.Context,
        action: String,
        input: JsonObject
    ): ToolResult = when (action) {
        "list" -> list()
        "cancel" -> cancel(appContext, input["title"]?.jsonPrimitive?.content?.trim() ?: "")
        else -> add(appContext, input)
    }

    private suspend fun add(appContext: android.content.Context, input: JsonObject): ToolResult {
        val title = input["title"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (title.isEmpty()) return ToolResult.err("缺少 title")
        val prompt = input["prompt"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (prompt.isEmpty()) return ToolResult.err("缺少 prompt（到点要执行的内容）")
        val repeat = when (input["repeat"]?.jsonPrimitive?.content?.trim()?.lowercase()) {
            "daily" -> com.example.zhipuquota.schedule.AgentSchedule.REPEAT_DAILY
            "weekly" -> com.example.zhipuquota.schedule.AgentSchedule.REPEAT_WEEKLY
            "monthly" -> com.example.zhipuquota.schedule.AgentSchedule.REPEAT_MONTHLY
            else -> com.example.zhipuquota.schedule.AgentSchedule.REPEAT_NONE
        }
        // weekly：目标周几（1=周一…7=周日）；monthly：目标几号（1-31）
        val day = input["day"]?.jsonPrimitive?.content?.trim()?.toIntOrNull() ?: 0
        // 工具语义 1=周一…7=周日 → Calendar.DAY_OF_WEEK（1=周日…7=周六）；存库统一 Calendar 语义
        val calDay = if (repeat == com.example.zhipuquota.schedule.AgentSchedule.REPEAT_WEEKLY && day in 1..7) day % 7 + 1 else day
        val now = System.currentTimeMillis()
        val triggerAt = when (repeat) {
            com.example.zhipuquota.schedule.AgentSchedule.REPEAT_WEEKLY ->
                ScheduleStore.nextWeeklyTrigger(calDay, input["at_time"]?.jsonPrimitive?.content ?: "08:00", now)
                    ?: ScheduleStore.nextTrigger(input["at_time"]?.jsonPrimitive?.content, null, now)
            com.example.zhipuquota.schedule.AgentSchedule.REPEAT_MONTHLY ->
                ScheduleStore.nextMonthlyTrigger(calDay, input["at_time"]?.jsonPrimitive?.content ?: "08:00", now)
                    ?: ScheduleStore.nextTrigger(input["at_time"]?.jsonPrimitive?.content, null, now)
            else -> ScheduleStore.nextTrigger(
                input["at_time"]?.jsonPrimitive?.content,
                input["in_minutes"]?.jsonPrimitive?.content?.toLongOrNull(),
                now
            )
        } ?: return ToolResult.err("at_time（HH:mm）与 in_minutes 提供其一且合法")
        // 同名任务先取消旧闹钟再覆盖，避免双闹钟；sessionId 迁移到新任务
        // （专属会话绑定不丢，下次触发继续复用而不是新建）
        var inheritedSessionId: String? = null
        AppGraph.scheduleStore.byTitle(title)?.let { old ->
            inheritedSessionId = old.sessionId
            ScheduleAlarm.cancel(appContext, old.id)
            AppGraph.scheduleStore.delete(old.id)
        }
        val s = com.example.zhipuquota.schedule.AgentSchedule(
            title = title, prompt = prompt, triggerAt = triggerAt, repeat = repeat,
            repeatDay = day, sessionId = inheritedSessionId
        )
        AppGraph.scheduleStore.add(s)
        ScheduleAlarm.arm(appContext, s)
        val at = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(triggerAt))
        val repeatText = when (repeat) {
            com.example.zhipuquota.schedule.AgentSchedule.REPEAT_DAILY -> "（每天重复）"
            com.example.zhipuquota.schedule.AgentSchedule.REPEAT_WEEKLY ->
                "（每周${com.example.zhipuquota.schedule.AgentSchedule.weekDayLabel(calDay)}重复）"
            com.example.zhipuquota.schedule.AgentSchedule.REPEAT_MONTHLY -> "（每月${calDay}日重复）"
            else -> ""
        }
        return ToolResult.ok(
            "已创建定时任务「$title」，下次触发 $at$repeatText，结果将进「定时·$title」会话"
        )
    }

    private suspend fun list(): ToolResult {
        val all = AppGraph.scheduleStore.schedules.value.filter { it.enabled }
        if (all.isEmpty()) return ToolResult.ok("当前没有定时任务")
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val body = all.joinToString("\n") {
            "- ${it.title}｜下次 ${fmt.format(Date(it.triggerAt))}｜${repeatLabel(it)}｜prompt: ${it.prompt.take(50)}"
        }
        return ToolResult.ok("共 ${all.size} 个定时任务：\n$body")
    }

    /** 重复模式显示名：每周X / 每月X日（repeatDay 缺失时从 triggerAt 反推）。 */
    private fun repeatLabel(s: com.example.zhipuquota.schedule.AgentSchedule): String {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = s.triggerAt }
        return when (s.repeatMode) {
            com.example.zhipuquota.schedule.AgentSchedule.REPEAT_DAILY -> "每天"
            com.example.zhipuquota.schedule.AgentSchedule.REPEAT_WEEKLY ->
                "每周" + com.example.zhipuquota.schedule.AgentSchedule.weekDayLabel(
                    s.repeatDay.takeIf { it in 1..7 } ?: cal.get(java.util.Calendar.DAY_OF_WEEK)
                )
            com.example.zhipuquota.schedule.AgentSchedule.REPEAT_MONTHLY ->
                "每月" + (s.repeatDay.takeIf { it in 1..31 } ?: cal.get(java.util.Calendar.DAY_OF_MONTH)) + "日"
            else -> "单次"
        }
    }

    private suspend fun cancel(appContext: android.content.Context, title: String): ToolResult {
        if (title.isEmpty()) return ToolResult.err("缺少 title（要取消的任务名）")
        val s = AppGraph.scheduleStore.byTitle(title) ?: return ToolResult.err("没有名为「$title」的定时任务")
        ScheduleAlarm.cancel(appContext, s.id)
        AppGraph.scheduleStore.delete(s.id)
        AppLog.d("AgentSchedule", "取消定时任务「$title」")
        return ToolResult.ok("已取消定时任务「$title」")
    }
}
