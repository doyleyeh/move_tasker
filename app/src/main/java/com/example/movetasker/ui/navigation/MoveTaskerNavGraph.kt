package com.example.movetasker.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.movetasker.ui.screens.LogsScreen
import com.example.movetasker.ui.screens.RuleEditorScreen
import com.example.movetasker.ui.screens.RulesScreen
import com.example.movetasker.util.MoveTaskerController
import com.example.movetasker.viewmodel.LogsViewModel
import com.example.movetasker.viewmodel.RulesViewModel

@Composable
fun MoveTaskerNavHost(
    permissionsGranted: Boolean,
    legacyPermissionsAvailable: Boolean,
    onRequestAllFilesPermission: () -> Unit,
    onRequestLegacyPermissions: () -> Unit,
    rulesViewModel: RulesViewModel = viewModel(),
    logsViewModel: LogsViewModel = viewModel()
) {
    val navController = rememberNavController()
    val loadedRules by rulesViewModel.loadedRules.collectAsState()
    val rulesLoaded = loadedRules != null
    val rules = loadedRules.orEmpty()
    val moveTaskerEnabled by rulesViewModel.moveTaskerEnabled.collectAsState()
    val logs by logsViewModel.logs.collectAsState()
    val context = LocalContext.current

    val hasEnabledSafRule = rules.any { it.enabled && it.isSafCapable() }
    val hasAnySafRule = rules.any { it.isSafCapable() }
    val hasLocalOnlyRules = rules.any { !it.isSafCapable() }
    val canAutomate = permissionsGranted || hasEnabledSafRule
    val canToggleAutomation = permissionsGranted || hasAnySafRule

    LaunchedEffect(moveTaskerEnabled, canAutomate, permissionsGranted, rulesLoaded) {
        if (!rulesLoaded && !permissionsGranted) return@LaunchedEffect
        if (moveTaskerEnabled && canAutomate) {
            MoveTaskerController.startMonitoring(context)
        } else {
            MoveTaskerController.stopMonitoring(context)
        }
    }

    NavHost(navController = navController, startDestination = "rules") {
        composable("rules") {
            RulesScreen(
                rules = rules,
                rulesLoaded = rulesLoaded,
                moveTaskerEnabled = moveTaskerEnabled,
                canToggleAutomation = canToggleAutomation,
                hasLocalOnlyRules = hasLocalOnlyRules,
                onToggleMoveTasker = { rulesViewModel.setMoveTaskerEnabled(it) },
                onAddRule = { navController.navigate("editor?ruleId=-1") },
                onEditRule = { id -> navController.navigate("editor?ruleId=$id") },
                onViewLogs = { navController.navigate("logs") },
                onToggleRule = { rule, enabled -> rulesViewModel.toggleRule(rule, enabled) },
                onDeleteRule = { rulesViewModel.deleteRule(it) },
                onRunRule = { rule, onComplete -> rulesViewModel.runRuleOnce(rule, onComplete) },
                permissionsGranted = permissionsGranted,
                legacyPermissionsAvailable = legacyPermissionsAvailable,
                onRequestAllFilesPermission = onRequestAllFilesPermission,
                onRequestLegacyPermissions = onRequestLegacyPermissions
            )
        }
        composable(
            route = "editor?ruleId={ruleId}",
            arguments = listOf(navArgument("ruleId") {
                type = NavType.LongType
                defaultValue = -1L
            })
        ) { backStackEntry ->
            val id = backStackEntry.arguments?.getLong("ruleId") ?: -1L
            RuleEditorScreen(
                ruleId = if (id == -1L) null else id,
                viewModel = rulesViewModel,
                hasAllFilesAccess = permissionsGranted,
                onFinished = { navController.popBackStack() }
            )
        }
        composable("logs") {
            LogsScreen(
                logs = logs,
                onBack = { navController.popBackStack() }
            )
        }
    }
}
