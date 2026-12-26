package com.example.zhipuquota.data

import kotlinx.serialization.Serializable

/** GET /api/monitor/usage/quota/limit 的原始响应。 */
@Serializable
data class QuotaResponse(
    val code: Int,
    val msg: String? = null,
    val success: Boolean,
    val data: QuotaData? = null
)

@Serializable
data class QuotaData(
    val level: String? = null,
    val limits: List<Limit> = emptyList()
)

@Serializable
data class Limit(
    val type: String,
    val percentage: Int = 0,
    val nextResetTime: Long? = null,
    val usage: Int? = null,
    val currentValue: Int? = null,
    val remaining: Int? = null,
    val unit: Int? = null,
    val number: Int? = null
)

/**
 * 把原始 limits 解析成 UI 直接可用的用量视图。
 *
 * limits 里包含 1 个 TIME_LIMIT（MCP 每月，按次）和 2 个 TOKENS_LIMIT（5 小时 / 7 天，按 percentage）。
 * 判别依据（2026-08-25 双 key 实测的固定字段）：unit=3(小时)×number=5 → 5 小时窗口；
 * unit=6(周)×number=1 → 7 天窗口。不再按 nextResetTime 排序猜——那只在特定查询相位碰巧正确。
 */
data class ResolvedUsage(
    val level: String?,
    val percent5h: Int,
    val percent7d: Int,
    val resetAt5h: Long?,      // 5 小时窗口的重置时间戳(ms)，可能缺失
    val resetAt7d: Long?,      // 7 天窗口的重置时间戳(ms)，可能缺失
    val mcpUsed: Int?,         // MCP 已用次数
    val mcpTotal: Int?         // MCP 总次数
) {
    /** 7 天窗口是否触发阈值告警（≥80%）。 */
    val isAlert: Boolean get() = percent7d >= 80 || percent5h >= 100

    /** 整体用量 = 两窗口较大者，用于排序与“用完”判定（≥100 视为用完）。 */
    val maxPercent: Int get() = maxOf(percent5h, percent7d)

    /** 是否已用完（任一窗口达 100%）。 */
    val exhausted: Boolean get() = maxPercent >= 100
}

fun QuotaData.resolve(): ResolvedUsage {
    val tokenLimits = limits.filter { it.type == "TOKENS_LIMIT" }
    var w5h = tokenLimits.firstOrNull { it.unit == 3 && it.number == 5 }
    var w7d = tokenLimits.firstOrNull { it.unit == 6 && it.number == 1 }
    // 兜底：个别返回缺 unit/number 时退回旧排序猜法（升序首个视为 7 天）
    if (w5h == null || w7d == null) {
        val sorted = tokenLimits.sortedBy { it.nextResetTime ?: Long.MAX_VALUE }
        if (w7d == null) w7d = sorted.getOrNull(0)
        if (w5h == null) w5h = sorted.getOrNull(1) ?: w7d
    }
    val mcp = limits.firstOrNull { it.type == "TIME_LIMIT" }
    return ResolvedUsage(
        level = level,
        percent5h = w5h?.percentage ?: 0,
        percent7d = w7d?.percentage ?: 0,
        resetAt5h = w5h?.nextResetTime,
        resetAt7d = w7d?.nextResetTime,
        mcpUsed = mcp?.currentValue,
        mcpTotal = mcp?.usage
    )
}

/** 把剩余毫秒格式化为 "11h12m" / "3d4h" / "12m"；<=0 返回空串。 */
fun formatRemaining(resetAt: Long?, now: Long): String {
    if (resetAt == null) return ""
    val ms = resetAt - now
    if (ms <= 0) return ""
    val totalMin = ms / 60_000
    val days = (totalMin / (60 * 24)).toInt()
    val hours = ((totalMin % (60 * 24)) / 60).toInt()
    val mins = (totalMin % 60).toInt()
    return when {
        days >= 1 -> "${days}d${hours}h"
        hours >= 1 -> "${hours}h${mins}m"
        else -> "${mins}m"
    }
}

/** 把查询时间戳格式化为相对中文，如 "刚刚 / 12分钟前 / 3小时前 / 2天前"。 */
fun formatRelative(past: Long, now: Long): String {
    val sec = (now - past) / 1000
    return when {
        sec < 60 -> "刚刚"
        sec < 3600 -> "${sec / 60}分钟前"
        sec < 86_400 -> "${sec / 3600}小时前"
        else -> "${sec / 86_400}天前"
    }
}
