package com.example.zhipuquota

import android.content.Context
import com.example.zhipuquota.chat.ChatEngine
import com.example.zhipuquota.data.AppSettings
import com.example.zhipuquota.data.ChatRepo
import com.example.zhipuquota.data.DefaultProviders
import com.example.zhipuquota.data.ProviderKeyStore
import com.example.zhipuquota.data.ToolRegistry
import com.example.zhipuquota.data.ZhipuApi
import com.example.zhipuquota.data.messages.MessagesClient
import com.example.zhipuquota.data.ThemeStore
import com.example.zhipuquota.data.TimeEventStore
import com.example.zhipuquota.vm.ChatRunner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

private const val TAG = "AppGraph"

/** 进程级依赖装配（个人侧载 App 规模下的简单单例）。 */
object AppGraph {
    lateinit var appContext: android.content.Context
        private set
    lateinit var providerStore: ProviderKeyStore
        private set
    lateinit var quotaApi: ZhipuApi
        private set
    lateinit var messagesClient: MessagesClient
        private set
    lateinit var chatRepo: ChatRepo
        private set
    lateinit var timeEventStore: TimeEventStore
        private set
    lateinit var toolRegistry: ToolRegistry
        private set
    lateinit var engine: ChatEngine
        private set
    lateinit var runner: ChatRunner
        private set
    lateinit var themeStore: ThemeStore
        private set
    lateinit var appSettings: AppSettings
        private set
    lateinit var scheduleStore: com.example.zhipuquota.schedule.ScheduleStore
        private set

    fun init(context: Context) {
        // 双重检查锁：闹钟/通知等后台入口与 Activity 可能并发首次进入。
        // 旧写法只检查 providerStore（第一个字段），并发时 B 线程看到首个字段已赋值
        // 就 return，而 A 线程可能还没赋到 appSettings → UninitializedPropertyAccessException
        if (::runner.isInitialized) return
        synchronized(this) {
            if (::runner.isInitialized) return
            val app = context.applicationContext
            appContext = app
            DefaultProviders.load(app)   // 私有种子 key 必须先于 ProviderKeyStore 读取
            providerStore = ProviderKeyStore(app)
            quotaApi = ZhipuApi()
            themeStore = ThemeStore(app)
            appSettings = AppSettings(app)
            com.example.zhipuquota.vm.InputDrafts.init(app)
            messagesClient = MessagesClient(keysProvider = { providerStore.current() })
            chatRepo = ChatRepo(File(app.filesDir, "chat").apply { mkdirs() })
            timeEventStore = TimeEventStore(File(app.filesDir, "time").apply { mkdirs() })
            scheduleStore = com.example.zhipuquota.schedule.ScheduleStore(
                File(app.filesDir, "schedule").apply { mkdirs() }
            )
            toolRegistry = ToolRegistry(disabledTools = { appSettings.disabledToolsNow() })
            engine = ChatEngine(messagesClient, chatRepo, app, appSettings, toolRegistry)
            runner = ChatRunner(app, engine, chatRepo)   // 最后赋值：作为「全部就绪」标志
            AppLog.i(TAG, "依赖装配完成")
        }
    }
}

/**
 * 进程入口（manifest android:name 指向此类）：依赖装配与仓库预热提前到 Application 阶段，
 * 磁盘读取与 Activity inflation 并行——首帧组合时会话列表大概率已就绪，冷启动不闪空列表。
 * VM 侧仍会调 warmup()：ensureLoaded 有锁幂等，并发时等在途装载完成，时序安全。
 */
class ZhiQuaApplication : android.app.Application() {
    private val appScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    override fun onCreate() {
        super.onCreate()
        AppGraph.init(applicationContext)
        appScope.launch {
            runCatching { AppGraph.chatRepo.warmup() }
                .onFailure { AppLog.w("ZhiQuaApplication", "仓库预热失败: ${it.message}") }
            // key 存储预热：首装落盘默认种子，老安装按种子版本补齐新预置的 key
            runCatching { AppGraph.providerStore.current() }
                .onFailure { AppLog.w("ZhiQuaApplication", "key 存储预热失败: ${it.message}") }
        }
    }
}

/** 前后台标记：MainActivity onStart/onStop 计数（单 Activity App），决定完成提醒走气泡还是通知。 */
object AppForeground {
    @Volatile private var started = 0
    val isForeground: Boolean get() = started > 0
    fun onActivityStarted() { started++ }
    fun onActivityStopped() { if (started > 0) started-- }
}

/** 跨组件会话跳转请求（通知点击 → MainActivity → ZhiQuaApp 消费后打开会话）。 */
object SessionNav {
    private val _open = MutableStateFlow<String?>(null)
    val open: StateFlow<String?> = _open.asStateFlow()
    fun request(sessionId: String) { _open.value = sessionId }
    fun consume() { _open.value = null }
}
