package com.example.zhipuquota

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.zhipuquota.notify.ChatNotifications
import com.example.zhipuquota.ui.theme.ZhipuTheme
import com.example.zhipuquota.vm.ChatViewModel
import com.example.zhipuquota.vm.QuotaViewModel
import com.example.zhipuquota.vm.SettingsViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TAG = "MainActivity"

class MainActivity : ComponentActivity() {

    // 拒绝也不影响后台保活与回复，只是收不到完成通知
    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // 工具运行时权限闸门（位置/日历/联系人等）：不再启动时申请，工具调用需要时按需弹框
    private val toolPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            com.example.zhipuquota.data.ToolPermissionGate.deliver(result)
        }

    // take_photo 工具：系统相机拍照写入 MediaStore uri，完成后由 PhotoCapture 取回
    private val photoLauncher =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            com.example.zhipuquota.data.PhotoCapture.deliver(ok)
        }

    // speech_input 工具：系统语音识别页，结果回传 SpeechCapture
    private val speechLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            com.example.zhipuquota.data.SpeechCapture.deliver(result.data)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 沉浸式：状态栏/导航栏透明；图标深浅色随主题切换重建（scrims 读系统对比度）
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        AppGraph.init(applicationContext)
        // 语言初始化：读持久化模式并解析生效语言
        val savedLang = kotlinx.coroutines.runBlocking {
            AppGraph.appSettings.langModeFlow.first()
        }
        Lang.init(applicationContext, savedLang)
        AppLog.i(TAG, "应用启动：初始化完成 lang=$savedLang")
        // 后台回复完成通知（13+ 运行时权限）
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        // 工具权限不再启动时申请：闸门注入 launcher，工具真正用到时按需弹系统授权框
        com.example.zhipuquota.data.ToolPermissionGate.dispatcher = { perms ->
            toolPermissions.launch(perms)
        }
        // 拍照/语音桥注入：工具发起时由这里拉起系统相机/语音页（漏注入会让工具等满 90s 超时）
        com.example.zhipuquota.data.PhotoCapture.dispatcher = { uri -> photoLauncher.launch(uri) }
        com.example.zhipuquota.data.SpeechCapture.dispatcher = { intent -> speechLauncher.launch(intent) }
        // 定时任务闹钟对账（闹钟不持久：重启/被杀后由此恢复；过期 daily 顺延、one-shot 清理）
        kotlinx.coroutines.MainScope().launch {
            runCatching { com.example.zhipuquota.schedule.ScheduleAlarm.rearmAll(applicationContext) }
                .onFailure { AppLog.w(TAG, "定时任务重挂失败", it) }
        }
        handleOpenSession(intent)
        setContent {
            val light = com.example.zhipuquota.ui.theme.isAppLightTheme()
            val dynamic by AppGraph.appSettings.dynamicColorFlow.collectAsState(initial = AppGraph.appSettings.dynamicColorNow())
            // 状态栏图标外观跟随「应用主题」：enableEdgeToEdge 默认读系统深色模式，
            // 系统亮色 + 应用深色时给黑图标，叠深色背景不可见（主题切换时同步更新）
            LaunchedEffect(light) {
                enableEdgeToEdge(
                    statusBarStyle = if (light)
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    else SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
                    navigationBarStyle = if (light)
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    else SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                )
            }
            ZhipuTheme(light = light, dynamic = dynamic) {
                val quotaVm: QuotaViewModel = viewModel(factory = vmFactory {
                    QuotaViewModel(AppGraph.providerStore, AppGraph.quotaApi)
                })
                val chatVm: ChatViewModel = viewModel(factory = vmFactory {
                    ChatViewModel(AppGraph.providerStore, AppGraph.chatRepo, AppGraph.runner)
                })
                val settingsVm: SettingsViewModel = viewModel(factory = vmFactory {
                    SettingsViewModel(AppGraph.providerStore, AppGraph.messagesClient)
                })
                ZhiQuaApp(chatVm, quotaVm, settingsVm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOpenSession(intent)
    }

    override fun onStart() {
        super.onStart()
        AppForeground.onActivityStarted()
        ChatNotifications.cancelDone(this)   // 已回前台：清掉历史完成通知
    }

    override fun onResume() {
        super.onResume()
        // 工具发起的挂起交互（相机/语音）：回前台立即拉起
        com.example.zhipuquota.data.PhotoCapture.dispatchPending { uri -> photoLauncher.launch(uri) }
        com.example.zhipuquota.data.SpeechCapture.dispatchPending { intent -> speechLauncher.launch(intent) }
    }

    override fun onStop() {
        super.onStop()
        AppForeground.onActivityStopped()
        com.example.zhipuquota.tts.TtsSpeaker.stop()   // 退后台即停播，回前台不续播
    }

    /** 通知点击携带的会话 id → 跳转请求（ZhiQuaApp 消费后打开对应会话）。 */
    private fun handleOpenSession(intent: Intent?) {
        intent?.getStringExtra(EXTRA_OPEN_SESSION)?.let(SessionNav::request)
    }

    companion object {
        const val EXTRA_OPEN_SESSION = "open_session_id"
    }
}

/** 简化 ViewModelProvider.Factory 样板。 */
inline fun <reified T : androidx.lifecycle.ViewModel> vmFactory(
    crossinline create: () -> T
): androidx.lifecycle.ViewModelProvider.Factory = object : androidx.lifecycle.ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <U : androidx.lifecycle.ViewModel> create(modelClass: Class<U>): U = create() as U
}
