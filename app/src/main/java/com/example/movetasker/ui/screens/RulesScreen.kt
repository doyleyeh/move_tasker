package com.example.movetasker.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.util.RuleRunResult
import java.util.Locale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RulesScreen(
    rules: List<RuleEntity>,
    rulesLoaded: Boolean = true,
    moveTaskerEnabled: Boolean,
    canToggleAutomation: Boolean,
    hasLocalOnlyRules: Boolean,
    onToggleMoveTasker: (Boolean) -> Unit,
    onAddRule: () -> Unit,
    onEditRule: (Long) -> Unit,
    onViewLogs: () -> Unit,
    onToggleRule: suspend (RuleEntity, Boolean) -> String?,
    onDeleteRule: (RuleEntity) -> Unit,
    onRunRule: (RuleEntity, (RuleRunResult) -> Unit) -> Unit,
    permissionsGranted: Boolean,
    legacyPermissionsAvailable: Boolean,
    onRequestAllFilesPermission: () -> Unit,
    onRequestLegacyPermissions: () -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    var showPermissionDialog by rememberSaveable { mutableStateOf(false) }
    var runningRuleIds by remember { mutableStateOf(setOf<Long>()) }

    LaunchedEffect(permissionsGranted) {
        if (permissionsGranted) {
            showPermissionDialog = false
        }
    }

    val handleRunRule: (RuleEntity) -> Unit = { rule ->
        if (!runningRuleIds.contains(rule.id)) {
            runningRuleIds = runningRuleIds + rule.id
            onRunRule(rule) { result ->
                runningRuleIds = runningRuleIds - rule.id
                coroutineScope.launch {
                    snackbarHostState.showSnackbar(formatRunResultMessage(rule, result))
                }
            }
        }
    }

    val handleToggle: (Boolean) -> Unit = { enabled ->
        if (enabled && !rulesLoaded && !permissionsGranted) {
            // Wait for Room rules to finish loading before showing permission UI
        } else if (enabled && !canToggleAutomation) {
            showPermissionDialog = true
            coroutineScope.launch {
                snackbarHostState.showSnackbar("Grant storage access or add a SAF rule to enable automation.")
            }
        } else {
            onToggleMoveTasker(enabled)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Move Tasker Rules") },
                actions = {
                    IconButton(onClick = onViewLogs) {
                        Icon(Icons.Default.History, contentDescription = "View Logs")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAddRule) {
                Icon(Icons.Default.Add, contentDescription = "Add rule")
            }
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            "Move Automation",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Monitor folders in the background and transfer files that match your rules.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = moveTaskerEnabled,
                        onCheckedChange = handleToggle
                    )
                }
                if (rulesLoaded && !permissionsGranted && (rules.isEmpty() || hasLocalOnlyRules)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (hasLocalOnlyRules) {
                                "Local folder rules require storage permission for background automation."
                            } else {
                                "Grant storage permission for local folder automation, or add a SAF folder rule."
                            },
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { showPermissionDialog = true }) {
                            Text("Grant")
                        }
                    }
                }
            }
            Text(
                text = "Rules",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )

            LazyColumn(
                modifier = Modifier.weight(1f, fill = true),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(rules, key = { it.id }) { rule ->
                    val isRunning = runningRuleIds.contains(rule.id)
                    RuleRow(
                        rule = rule,
                        isRunning = isRunning,
                        onEditRule = { onEditRule(rule.id) },
                        onToggle = { enabled ->
                            coroutineScope.launch {
                                onToggleRule(rule, enabled)?.let { snackbarHostState.showSnackbar(it) }
                            }
                        },
                        onDelete = { onDeleteRule(rule) },
                        onRunOnce = { handleRunRule(rule) }
                    )
                }
            }
        }
    }

    if (rulesLoaded && showPermissionDialog && !permissionsGranted) {
        AlertDialog(
            onDismissRequest = { showPermissionDialog = false },
            title = { Text("Permissions Required") },
            text = { Text("Enable storage access so Move Tasker can monitor and transfer local files automatically.") },
            confirmButton = {
                TextButton(onClick = {
                    showPermissionDialog = false
                    onRequestAllFilesPermission()
                }) {
                    Text("Setup Permissions")
                }
            },
            dismissButton = {
                Row {
                    if (legacyPermissionsAvailable) {
                        TextButton(onClick = {
                            showPermissionDialog = false
                            onRequestLegacyPermissions()
                        }) {
                            Text("Media access")
                        }
                    }
                    TextButton(onClick = { showPermissionDialog = false }) {
                        Text("Not now")
                    }
                }
            }
        )
    }
}

@Composable
private fun RuleRow(
    rule: RuleEntity,
    isRunning: Boolean,
    onEditRule: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onRunOnce: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onEditRule() },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(rule.name, style = MaterialTheme.typography.titleMedium)
                    Text("${rule.sourcePath} -> ${rule.destinationPath}", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = rule.enabled, onCheckedChange = onToggle)
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = formatTransferSummary(rule),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Filter: ${rule.fileTypeFilter}${rule.extensionsFilter?.let { " ($it)" } ?: ""}",
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onRunOnce,
                    modifier = Modifier.weight(1f),
                    enabled = !isRunning
                ) {
                    Text(if (isRunning) "Running..." else "Run once")
                }
                OutlinedButton(
                    onClick = onDelete,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    )
                ) {
                    Text("Delete")
                }
            }
        }
    }
}

internal fun formatTransferSummary(rule: RuleEntity): String {
    val parts = mutableListOf(
        when (rule.transferMode) {
            TransferMode.MOVE -> "Move"
            TransferMode.COPY -> "Copy"
        },
        if (rule.includeSubfolders) "Subfolders" else "Top-level",
        when (rule.conflictPolicy) {
            ConflictPolicy.RENAME -> "Rename"
            ConflictPolicy.SKIP -> "Skip"
            ConflictPolicy.OVERWRITE -> "Overwrite"
        }
    )
    if (rule.wifiOnly) {
        parts += "Wi-Fi"
    }
    return parts.joinToString(" · ")
}

internal fun formatRunResultMessage(rule: RuleEntity, result: RuleRunResult): String {
    val verb = when (rule.transferMode) {
        TransferMode.MOVE -> "Moved"
        TransferMode.COPY -> "Copied"
    }
    val hasError = !result.error.isNullOrBlank()
    if (!hasError && result.deferredForWifi) {
        return "Deferred until connected to Wi-Fi."
    }

    val waiting = result.waitingForStability.coerceAtLeast(0)
    val pending = result.waitingForDestination.coerceAtLeast(0)
    val skipped = (result.skipped - waiting - pending).coerceAtLeast(0)
    val transferredSuffix = if (hasError) "" else " file(s)"
    val summary = buildList {
        if (result.transferred > 0) add("$verb ${result.transferred}$transferredSuffix")
        if (skipped > 0) add("skipped $skipped")
        if (waiting > 0) add("$waiting waiting for stability")
        if (pending > 0) add("$pending waiting for the destination provider")
        if (result.failed > 0) add("failed ${result.failed}")
    }.joinToString(", ").replaceFirstChar { it.uppercase(Locale.ROOT) }

    return when {
        hasError && summary.isEmpty() -> "Error: ${result.error}"
        hasError -> "$summary. Error: ${result.error}"
        summary.isEmpty() -> "No matching files found."
        else -> "$summary."
    }
}
