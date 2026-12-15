package com.novaime.android

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowInsetsControllerCompat
import com.novaime.android.engine.NeuralModelManager
import com.novaime.android.engine.NovaLexiconStore
import com.novaime.android.settings.NovaSettingsRepository
import com.novaime.android.settings.ThemeMode
import com.novaime.android.ui.sandbox.SandboxScreen
import com.novaime.android.ui.sandbox.SettingsDestination
import com.novaime.android.ui.sandbox.SettingsScreen
import com.novaime.android.ui.theme.NovaImeTheme

/**
 * 主界面完全对标 Gboard 设置入口风格：
 * - 外层 Surface 铺满全屏（含状态栏与手势导航栏背后），杜绝深色模式下状态栏/底栏出现白条与图标隐身。
 * - 动态同步状态栏/导航栏图标深浅色，跟随用户「浅色 / 深色 / 跟随系统」切换实时更新。
 */
class MainActivity : ComponentActivity() {

    private val openSettingsNonce = mutableIntStateOf(0)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_SETTINGS_TAB, false)) {
            openSettingsNonce.intValue++
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS_TAB, false) == true) {
            openSettingsNonce.intValue++
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
        )

        val settingsRepo = NovaSettingsRepository.getInstance(this)
        val lexiconStore = NovaLexiconStore.getInstance(this)
        val modelManager = NeuralModelManager.getInstance(this).apply { ensureInitializedAsync() }

        setContent {
            val settings by settingsRepo.settings.collectAsState()
            var inSandbox by rememberSaveable { mutableStateOf(false) }
            var sandboxStartInResize by rememberSaveable { mutableStateOf(false) }
            var settingsDest by rememberSaveable { mutableStateOf(SettingsDestination.HOME) }

            // 响应键盘内「完整设置」按钮传入的 EXTRA_OPEN_SETTINGS_TAB，确保立刻切回设置主页
            LaunchedEffect(openSettingsNonce.intValue) {
                if (openSettingsNonce.intValue > 0) {
                    inSandbox = false
                    sandboxStartInResize = false
                    settingsDest = SettingsDestination.HOME
                }
            }

            val darkTheme = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }

            NovaImeTheme(
                themeMode = settings.themeMode,
                dynamicColor = settings.dynamicColor
            ) {
                val bgArgb = MaterialTheme.colorScheme.background.toArgb()

                // 精确同步系统状态栏与底部导航栏图标明暗色，并确保窗口底色与当前主题一致
                LaunchedEffect(darkTheme, bgArgb) {
                    runCatching {
                        window.decorView.setBackgroundColor(bgArgb)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            window.isNavigationBarContrastEnforced = false
                        }
                        val controller = WindowInsetsControllerCompat(window, window.decorView)
                        controller.isAppearanceLightStatusBars = !darkTheme
                        controller.isAppearanceLightNavigationBars = !darkTheme
                    }
                }

                // 外层 Surface 不加 padding，完整延伸到状态栏和手势条背后
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // 安全区 padding 只作用于内层内容容器
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .safeDrawingPadding()
                    ) {
                        if (inSandbox) {
                            BackHandler {
                                sandboxStartInResize = false
                                inSandbox = false
                            }
                            SandboxScreen(
                                settings = settings,
                                settingsRepo = settingsRepo,
                                lexiconStore = lexiconStore,
                                modelManager = modelManager,
                                startInResizeMode = sandboxStartInResize,
                                onConsumeResizeLaunchFlag = { sandboxStartInResize = false },
                                onBackToSettings = {
                                    sandboxStartInResize = false
                                    inSandbox = false
                                }
                            )
                        } else {
                            SettingsScreen(
                                currentDestination = settingsDest,
                                onNavigate = { settingsDest = it },
                                onOpenSandbox = { startResize ->
                                    sandboxStartInResize = startResize
                                    inSandbox = true
                                },
                                settings = settings,
                                settingsRepo = settingsRepo,
                                lexiconStore = lexiconStore,
                                modelManager = modelManager
                            )
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_SETTINGS_TAB = "open_settings_tab"
    }
}
