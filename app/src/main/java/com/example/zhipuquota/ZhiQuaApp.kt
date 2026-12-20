package com.example.zhipuquota
import androidx.compose.runtime.collectAsState

import com.example.zhipuquota.R
import com.example.zhipuquota.appString

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.HourglassFull
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.QueryStats
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.zhipuquota.ui.AgentTab
import com.example.zhipuquota.ui.QuotaTab
import com.example.zhipuquota.ui.SettingsTab
import com.example.zhipuquota.vm.ChatViewModel
import com.example.zhipuquota.vm.QuotaViewModel
import com.example.zhipuquota.vm.SettingsViewModel
import com.example.zhipuquota.vm.TurnDone
import kotlinx.coroutines.delay

/** 底部三 tab：Agent / Quota / 设置；含回合完成气泡与通知跳转。 */
@Composable
fun ZhiQuaApp(
    chatViewModel: ChatViewModel,
    quotaViewModel: QuotaViewModel,
    settingsViewModel: SettingsViewModel
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var bubble by remember { mutableStateOf<TurnDone?>(null) }

    // 底部 tab 双击检测：300ms 内连点同一 tab → 触发该 tab 的双击动作（列表回顶/回首页/刷新）
    var lastTabAt by remember { mutableStateOf(0L) }
    var lastTabIdx by remember { mutableStateOf(-1) }
    fun tabClick(idx: Int, onDouble: () -> Unit = {}) {
        val now = System.currentTimeMillis()
        if (idx == lastTabIdx && now - lastTabAt < 300) {
            lastTabIdx = -1
            onDouble()
        } else {
            lastTabAt = now; lastTabIdx = idx
        }
        tab = idx
        // 原有逻辑：切 tab 关闭全屏查看器
        com.example.zhipuquota.ui.MermaidViewerNav.close()
        com.example.zhipuquota.ui.HtmlViewerNav.close()
    }

    // 通知点击的跳转请求：切到 Agent tab 并打开目标会话
    LaunchedEffect(Unit) {
        SessionNav.open.collect { id ->
            if (id != null) {
                tab = 0
                chatViewModel.openSession(id)
                SessionNav.consume()
            }
        }
    }
    // 回合完成且非当前会话 → 应用内气泡（后台完成的走通知栏）
    LaunchedEffect(Unit) {
        AppGraph.runner.completions.collect { done ->
            if (!done.stopped && done.sessionId != chatViewModel.ui.value.currentSession?.id) {
                bubble = done
            }
        }
    }
    // 气泡 6 秒无操作自动消失
    LaunchedEffect(bubble) {
        if (bubble != null) {
            delay(6000)
            bubble = null
        }
    }

    // 消息字号档位：CompositionLocal 下发，消息组件读取（UI 骨架字号不受影响）
    val fontScale by AppGraph.appSettings.fontScaleFlow.collectAsState(initial = AppGraph.appSettings.fontScaleNow())

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        // 状态栏 inset 交给各 tab 内部的 TopAppBar 处理，避免双重内边距把标题推离状态栏
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.background) {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tabClick(0) { com.example.zhipuquota.ui.AgentTabNav.scrollTopTick++ } },
                    icon = { Icon(Icons.AutoMirrored.Filled.Chat, appString(R.string.tab_agent_sessions)) },
                    label = { Text("Agent") },
                    colors = navItemColors()
                )
                // 计时 tab：动效沙漏图标（选中=满沙 HourglassFull，未选=空沙 HourglassEmpty）
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tabClick(1) },
                    icon = {
                        Icon(
                            if (tab == 1) Icons.Default.HourglassFull else Icons.Default.HourglassEmpty,
                            appString(R.string.time_title)
                        )
                    },
                    label = { Text(appString(R.string.time_title)) },
                    colors = navItemColors()
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tabClick(2) { quotaViewModel.refreshAll() } },
                    icon = { Icon(Icons.Default.QueryStats, appString(R.string.quota_tab)) },
                    label = { Text("Quota") },
                    colors = navItemColors()
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tabClick(3) { com.example.zhipuquota.ui.SettingsNav.goHomeTick++ } },
                    icon = { Icon(Icons.Default.Settings, appString(R.string.settings)) },
                    label = { Text(appString(R.string.settings)) },
                    colors = navItemColors()
                )
            }
        }
    ) { padding ->
        androidx.compose.runtime.CompositionLocalProvider(
            com.example.zhipuquota.ui.LocalFontScale provides fontScale
        ) {
        Box(Modifier.fillMaxSize()) {
            when (tab) {
                // AgentTab：consumeWindowInsets 让 ChatScreen 的 imePadding 扣掉已消费的导航栏高度，
                // 否则键盘弹出时输入栏悬在键盘上方一个导航栏的高度
                0 -> AgentTab(chatViewModel, settingsViewModel, Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding))
                1 -> com.example.zhipuquota.ui.TimeTab(Modifier.fillMaxSize().padding(padding))
                2 -> QuotaTab(quotaViewModel, chatViewModel, Modifier.fillMaxSize().padding(padding))
                3 -> SettingsTab(settingsViewModel, chatViewModel, Modifier.fillMaxSize().padding(padding))
            }
            bubble?.let { b ->
                TurnBubble(
                    done = b,
                    onOpen = {
                        tab = 0
                        chatViewModel.openSession(b.sessionId)
                        bubble = null
                    },
                    onDismiss = { bubble = null },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = padding.calculateBottomPadding() + 12.dp)
                )
            }
            // 全屏查看器覆盖层（mermaid/html，代码块工具条唤起）：
            // 抽成独立 composable —— 导航位状态只重组 ViewerOverlays 自身，
            // 不重执行 when(tab)（否则开/关全屏会拖整个聊天树重组，标题首帧被拖慢）
            ViewerOverlays(padding)
        }
        }
    }
}

/** 全屏查看器覆盖层：独立重组作用域（读导航位状态在此层内），padding 避让底部导航。 */
@Composable
private fun ViewerOverlays(padding: androidx.compose.foundation.layout.PaddingValues) {
    com.example.zhipuquota.ui.MermaidViewerNav.source?.let { src ->
        com.example.zhipuquota.ui.MermaidViewerScreen(
            source = src,
            onBack = { com.example.zhipuquota.ui.MermaidViewerNav.close() },
            modifier = Modifier.fillMaxSize().padding(padding)
        )
    }
    com.example.zhipuquota.ui.HtmlViewerNav.source?.let { src ->
        com.example.zhipuquota.ui.HtmlViewerScreen(
            source = src,
            snapshot = com.example.zhipuquota.ui.HtmlViewerNav.snapshot,
            onBack = { com.example.zhipuquota.ui.HtmlViewerNav.close() },
            modifier = Modifier.fillMaxSize().padding(padding)
        )
    }
}

/** 应用内完成气泡：非当前会话的回合完成时悬浮提醒，点击（或「查看」）进入会话。 */
@Composable
private fun TurnBubble(
    done: TurnDone,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val ok = done.error == null
    Surface(
        shape = RoundedCornerShape(26.dp),
        color = if (ok) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.errorContainer,
        shadowElevation = 8.dp,
        modifier = modifier.clickable(onClick = onOpen)
    ) {
        Row(
            Modifier.padding(start = 14.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (ok) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
                contentDescription = null,
                tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "「${done.title.take(10)}」${if (ok) appString(R.string.replied) else appString(R.string.notif_failed)}",
                fontSize = 13.sp, maxLines = 1,
                color = MaterialTheme.colorScheme.onBackground
            )
            TextButton(onClick = onOpen) { Text(appString(R.string.view)) }
            IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                Icon(
                    Icons.Default.Close, appString(R.string.close_bubble),
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.5f)
                )
            }
        }
    }
}

@Composable
private fun navItemColors() = NavigationBarItemDefaults.colors(
    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
    selectedIconColor = MaterialTheme.colorScheme.primary,
    selectedTextColor = MaterialTheme.colorScheme.primary,
    unselectedIconColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f),
    unselectedTextColor = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f)
)
