package com.example.examscan

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.examscan.data.ThemeMode
import com.example.examscan.ui.AppViewModel
import com.example.examscan.ui.ConfirmDeleteIconButton
import com.example.examscan.ui.ExamScanMaterialTheme
import com.example.examscan.ui.ExamScreen
import com.example.examscan.ui.HomeScreen
import com.example.examscan.ui.PageImageEditorScreen
import com.example.examscan.ui.PaperScreen
import com.example.examscan.ui.SettingsScreen
import com.example.examscan.ui.resolveDarkTheme

class MainActivity : ComponentActivity() {
    private val vm by viewModels<AppViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
        )
        super.onCreate(savedInstanceState)
        setContent {
            val settings by vm.settings.collectAsStateWithLifecycle()
            val themeMode = settings?.themeMode ?: ThemeMode.LIGHT
            val isDark = resolveDarkTheme(themeMode)

            DisposableEffect(isDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT
                        )
                    },
                    navigationBarStyle = if (isDark) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT
                        )
                    }
                )
                onDispose {}
            }

            ExamScanTheme(themeMode = themeMode) {
                ExamScanApp(vm)
            }
        }
    }
}

@Composable
fun ExamScanTheme(
    themeMode: ThemeMode = ThemeMode.LIGHT,
    content: @Composable () -> Unit
) {
    ExamScanMaterialTheme(themeMode = themeMode, content = content)
}

@Composable
fun ConfirmDeleteButton(description: String, onConfirm: () -> Unit) {
    ConfirmDeleteIconButton(description = description, onConfirm = onConfirm)
}

@Composable
fun ExamScanApp(vm: AppViewModel) {
    val nav = rememberNavController()
    NavHost(navController = nav, startDestination = "home") {
        composable("home") { HomeScreen(vm, nav) }
        composable("exam/{id}") { backStack ->
            val id = backStack.arguments?.getString("id")?.toLongOrNull() ?: return@composable
            ExamScreen(vm, nav, id)
        }
        composable("paper/{id}/{expected}") { backStack ->
            val id = backStack.arguments?.getString("id")?.toLongOrNull() ?: return@composable
            val expected = backStack.arguments?.getString("expected")?.toIntOrNull() ?: return@composable
            PaperScreen(vm, nav, id, expected)
        }
        composable("settings") { SettingsScreen(vm, nav) }
        composable("edit/{id}") { backStack ->
            val id = backStack.arguments?.getString("id")?.toLongOrNull() ?: return@composable
            PageImageEditorScreen(vm, nav, id)
        }
    }
}
