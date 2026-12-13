package com.bilimind.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.bilimind.app.R
import com.bilimind.app.di.AppGraph
import com.bilimind.app.ui.home.HomeScreen
import com.bilimind.app.ui.placeholder.DownloadsScreen
import com.bilimind.app.ui.placeholder.ModelsScreen
import com.bilimind.app.ui.placeholder.SettingsScreen

/** 底部导航的四个一级入口。保持简洁，不为展示功能堆砌按钮。 */
private enum class TopDestination(
    val route: String,
    val labelRes: Int,
    val icon: ImageVector,
) {
    HOME("home", R.string.nav_home, Icons.Outlined.Home),
    DOWNLOADS("downloads", R.string.nav_downloads, Icons.Outlined.Download),
    MODELS("models", R.string.nav_models, Icons.Outlined.Tune),
    SETTINGS("settings", R.string.nav_settings, Icons.Outlined.Settings),
}

/**
 * 应用根：底部导航 + 四个一级页面。
 *
 * 导航栏只在**一级页面**显示；进入视频详情等二级页面时整屏沉浸，
 * 避免底部栏和页面内的操作条抢视觉焦点。
 */
@Composable
fun BiliMindRoot(graph: AppGraph) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    val showBottomBar = TopDestination.entries.any { dest ->
        currentDestination?.hierarchy?.any { it.route == dest.route } == true
    }

    Scaffold(
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    TopDestination.entries.forEach { dest ->
                        val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                        NavigationBarItem(
                            selected = selected,
                            onClick = {
                                if (!selected) {
                                    navController.navigate(dest.route) {
                                        // 一级页面之间切换不堆栈：反复点首页不该产生回退历史。
                                        popUpTo(navController.graph.findStartDestination().id) {
                                            saveState = true
                                        }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            },
                            icon = { Icon(dest.icon, contentDescription = null) },
                            label = { Text(stringResource(dest.labelRes)) },
                            colors = NavigationBarItemDefaults.colors(),
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            NavHost(
                navController = navController,
                startDestination = TopDestination.HOME.route,
            ) {
                composable(TopDestination.HOME.route) {
                    HomeScreen(graph = graph)
                }
                composable(TopDestination.DOWNLOADS.route) {
                    DownloadsScreen()
                }
                composable(TopDestination.MODELS.route) {
                    ModelsScreen(graph = graph)
                }
                composable(TopDestination.SETTINGS.route) {
                    SettingsScreen()
                }
            }
        }
    }
}
