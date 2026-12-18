package com.example.zhipuquota

import android.util.Log

/**
 * 全局日志工具：统一 tag 前缀 + 分级开关，封装 android.util.Log。
 *
 * 约定：每个类持有自己的 TAG 常量，调用时传入；输出 tag 为 "ZhiQua/类TAG"，
 * logcat 按 `tag:ZhiQua/` 过滤即可看到本应用全部日志。
 * ```
 * class ChatRunner {
 *     private companion object { const val TAG = "ChatRunner" }
 *     fun start() = AppLog.d(TAG, "start")
 *     fun fail(e: IOException) = AppLog.e(TAG, "download failed", e)
 * }
 * ```
 * D 级日志仅在 debug 包输出（[verbose] 默认取 BuildConfig.DEBUG）；
 * I/W/E 始终输出；联调时可在 release 包运行时把 [verbose] 置 true。
 */
object AppLog {

    /** 全局统一 tag 前缀。 */
    const val PREFIX = "ZhiQua"

    /** 是否输出 D 级日志；默认 debug 包 true / release 包 false。 */
    @Volatile
    var verbose: Boolean = BuildConfig.DEBUG

    fun d(tag: String, msg: String, tr: Throwable? = null) {
        if (verbose) {
            if (tr == null) Log.d(fullTag(tag), msg) else Log.d(fullTag(tag), msg, tr)
        }
    }

    fun i(tag: String, msg: String, tr: Throwable? = null) {
        if (tr == null) Log.i(fullTag(tag), msg) else Log.i(fullTag(tag), msg, tr)
    }

    fun w(tag: String, msg: String, tr: Throwable? = null) {
        if (tr == null) Log.w(fullTag(tag), msg) else Log.w(fullTag(tag), msg, tr)
    }

    fun e(tag: String, msg: String, tr: Throwable? = null) {
        if (tr == null) Log.e(fullTag(tag), msg) else Log.e(fullTag(tag), msg, tr)
    }

    private fun fullTag(tag: String) = "$PREFIX/$tag"
}
