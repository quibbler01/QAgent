package com.example.zhipuquota

import kotlinx.coroutines.flow.first

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.example.zhipuquota.notify.ChatNotifications

private const val TAG = "KeepAlive"

/**
 * 会话回合保活前台服务：有回合执行期间保持前台，进程不被系统冻结，
 * 应用退到桌面/其他应用后网络流继续。
 *
 * 前台通知 = 当前绑定会话的「生成中」通知（同一 id，系统只显示一条，不与
 * 会话级通知重复）；绑定会话结束后若仍有其他活跃回合，重绑下一个会话；
 * 全部结束自停（前台通知随之消失）。
 */
class ChatKeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val sid = intent?.getStringExtra(EXTRA_SID)
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: return START_NOT_STICKY
        if (sid == null) return START_NOT_STICKY

        // 保活通知开关：关闭时仍需前台通知（服务合规），但静默（PRIORITY_MIN 不浮窗）
        val keepAliveNotif = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(500) {
                AppGraph.appSettings.notifKeepAliveFlow.first()
            } ?: true
        }

        ChatNotifications.foregroundSessionId = sid
        val notification = ChatNotifications.sessionOngoingNotification(
            this, sid, title, silent = !keepAliveNotif
        )
        val notifId = ChatNotifications.sessionOngoingId(sid)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(notifId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(notifId, notification)
        }
        AppLog.i(TAG, "前台保活绑定 session=$sid title=$title silent=${!keepAliveNotif}")
        return START_NOT_STICKY
    }

    /** Android 15 对 dataSync 类型有 6 小时超时：到时直接退台（回合早已结束）。 */
    override fun onTimeout(startId: Int) {
        AppLog.w(TAG, "dataSync 前台服务 6 小时超时，退台")
        stopSelf()
    }

    companion object {
        private const val EXTRA_SID = "sid"
        private const val EXTRA_TITLE = "title"

        /** 启动（或重入）服务并把前台通知绑定到指定会话的通知 id。 */
        fun bind(context: Context, sessionId: String, title: String) {
            ChatNotifications.ensureChannels(context)
            ContextCompat.startForegroundService(
                context,
                Intent(context, ChatKeepAliveService::class.java)
                    .putExtra(EXTRA_SID, sessionId)
                    .putExtra(EXTRA_TITLE, title)
            )
        }

        fun stop(context: Context) {
            AppLog.d(TAG, "停止保活服务")
            ChatNotifications.foregroundSessionId = null
            context.stopService(Intent(context, ChatKeepAliveService::class.java))
        }
    }
}
