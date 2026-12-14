package com.example.movetasker.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.storage.EndpointResolver
import com.example.movetasker.viewmodel.RulesViewModel
import com.example.movetasker.viewmodel.recoverEditorSave
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleEditorScreen(
    ruleId: Long?,
    viewModel: RulesViewModel,
    hasAllFilesAccess: Boolean,
    onFinished: () -> Unit
) {
    val ruleFlow = remember(ruleId) {
        ruleId?.let { viewModel.observeRule(it) } ?: flowOf(null)
    }
    val existingRule by ruleFlow.collectAsState(initial = null)
    val rules by viewModel.loadedRules.collectAsState()

    val context = LocalContext.current
    val scrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    val sourcePickGeneration = remember { AtomicInteger(0) }
    val destinationPickGeneration = remember { AtomicInteger(0) }
    var grantRevision by rememberSaveable { mutableIntStateOf(0) }

    var initializedForRuleId by rememberSaveable { mutableStateOf<Long?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var source by rememberSaveable { mutableStateOf("") }
    var sourceUri by rememberSaveable { mutableStateOf<String?>(null) }
    var destination by rememberSaveable { mutableStateOf("") }
    var destinationUri by rememberSaveable { mutableStateOf<String?>(null) }
    var extensions by rememberSaveable { mutableStateOf("") }
    var enabled by rememberSaveable { mutableStateOf(true) }
    var fileType by rememberSaveable { mutableStateOf(FileTypeFilter.IMAGE) }
    var transferMode by rememberSaveable { mutableStateOf(TransferMode.MOVE) }
    var includeSubfolders by rememberSaveable { mutableStateOf(false) }
    var conflictPolicy by rememberSaveable { mutableStateOf(ConflictPolicy.RENAME) }
    var wifiOnly by rememberSaveable { mutableStateOf(false) }
    var waitForStableFiles by rememberSaveable { mutableStateOf(false) }
    val editorKey = rememberSaveable { java.util.UUID.randomUUID().toString() }
    var saving by rememberSaveable { mutableStateOf(false) }
    var saveError by rememberSaveable { mutableStateOf<String?>(null) }
    var previousMaxId by rememberSaveable { mutableLongStateOf(0L) }
    var recoveredRuleId by rememberSaveable { mutableStateOf<Long?>(null) }
    var canRetrySave by rememberSaveable { mutableStateOf(true) }

    val sourcePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            persistUriPermission(context, it)
            grantRevision++
            val pickedUriString = it.toString()
            val generation = sourcePickGeneration.incrementAndGet()
            if (sourceUri != pickedUriString) {
                source = ""
            }
            sourceUri = pickedUriString
            val appContext = context.applicationContext ?: context
            coroutineScope.launch {
                val displayName = withContext(Dispatchers.IO) {
                    EndpointResolver.formatSafDisplayName(appContext, it)
                }
                if (sourcePickGeneration.get() == generation && sourceUri == pickedUriString) {
                    source = displayName
                }
            }
        }
    }
    val destinationPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let {
            persistUriPermission(context, it)
            grantRevision++
            val pickedUriString = it.toString()
            val generation = destinationPickGeneration.incrementAndGet()
            if (destinationUri != pickedUriString) {
                destination = ""
            }
            destinationUri = pickedUriString
            val appContext = context.applicationContext ?: context
            coroutineScope.launch {
                val displayName = withContext(Dispatchers.IO) {
                    EndpointResolver.formatSafDisplayName(appContext, it)
                }
                if (destinationPickGeneration.get() == generation && destinationUri == pickedUriString) {
                    destination = displayName
                }
            }
        }
    }

    val openSourceBrowser = { sourcePicker.launch(null) }
    val openDestinationBrowser = { destinationPicker.launch(null) }

    LaunchedEffect(existingRule) {
        val rule = existingRule ?: return@LaunchedEffect
        if (initializedForRuleId != rule.id) {
            name = rule.name
            source = rule.sourcePath
            sourceUri = rule.sourceUri
            destination = rule.destinationPath
            destinationUri = rule.destinationUri
            extensions = rule.extensionsFilter.orEmpty()
            enabled = rule.enabled
            fileType = rule.fileTypeFilter
            transferMode = rule.transferMode
            includeSubfolders = rule.includeSubfolders
            conflictPolicy = rule.conflictPolicy
            wifiOnly = rule.wifiOnly
            waitForStableFiles = rule.waitForStableFiles
            initializedForRuleId = rule.id
        }
    }

    val isSourceNonPrimarySaf = EndpointResolver.isNonPrimarySafUri(sourceUri)
    val isDestinationNonPrimarySaf = EndpointResolver.isNonPrimarySafUri(destinationUri)
    val showWifiOnly = isSourceNonPrimarySaf || isDestinationNonPrimarySaf
    val draft = RuleEntity(
        id = ruleId ?: recoveredRuleId ?: 0L, name = name, sourcePath = source, destinationPath = destination,
        sourceUri = sourceUri, destinationUri = destinationUri, fileTypeFilter = fileType, extensionsFilter = extensions,
        enabled = enabled, transferMode = transferMode, includeSubfolders = includeSubfolders,
        conflictPolicy = conflictPolicy, wifiOnly = showWifiOnly && wifiOnly, waitForStableFiles = waitForStableFiles
    )
    LaunchedEffect(saving, editorKey, rules != null) {
        if (!saving) return@LaunchedEffect
        val request = viewModel.pendingEditorSave(editorKey)
        if (request != null) {
            saveError = request.await()
            saving = false
            if (saveError == null) onFinished()
        } else {
            val persistedRules = rules ?: return@LaunchedEffect
            val recovery = recoverEditorSave(draft, previousMaxId, persistedRules)
            recoveredRuleId = recovery.existingId
            saveError = recovery.message
            canRetrySave = recovery.canRetry
            saving = false
        }
    }
    if (saving) {
        Scaffold(topBar = { TopAppBar(title = { Text("Saving rule") }) }) { padding ->
            Text("Waiting for the save result…", modifier = Modifier.padding(padding).padding(16.dp))
        }
        return
    }

    val staticOverlapError = if (
        (source.isNotBlank() || !sourceUri.isNullOrBlank()) &&
        (destination.isNotBlank() || !destinationUri.isNullOrBlank())
    ) {
        EndpointResolver.checkOverlapError(
            sourcePath = source.trim(),
            sourceUri = sourceUri,
            destPath = destination.trim(),
            destUri = destinationUri,
            includeSubfolders = includeSubfolders
        )
    } else {
        null
    }

    val check = folderChecks(existingRule, sourceUri, destinationUri, transferMode, includeSubfolders, grantRevision > 0)
    val needsCheck = staticOverlapError == null && check != FolderChecks() && source.isNotBlank() && destination.isNotBlank()
    val validation = remember(sourceUri, destinationUri, transferMode, includeSubfolders, grantRevision, check, needsCheck, hasAllFilesAccess) {
        mutableStateOf<FolderValidation>(if (needsCheck) FolderValidation.Pending else FolderValidation.Done(null))
    }
    LaunchedEffect(validation) {
        if (!needsCheck) return@LaunchedEffect
        val error = withContext(Dispatchers.IO) {
            try {
                val grants = context.contentResolver.persistedUriPermissions
                val readable = grants.filter { it.isReadPermission }.mapTo(mutableSetOf()) { it.uri.toString() }
                val writable = grants.filter { it.isWritePermission }.mapTo(mutableSetOf()) { it.uri.toString() }
                fun needsGrant(uri: String?) = EndpointResolver.usesDocumentProvider(uri, hasAllFilesAccess)
                folderGrantError(sourceUri.takeIf { check.source && needsGrant(it) },
                    destinationUri.takeIf { check.destination && needsGrant(it) }, transferMode, readable, writable)
                    ?: if (check.overlap) {
                        EndpointResolver.checkOverlapError(context, source.trim(), sourceUri, destination.trim(), destinationUri, true)
                    } else null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                "Could not check folder access. Select the folders again."
            }
        }
        validation.value = FolderValidation.Done(error)
    }
    val folderError = staticOverlapError ?: (validation.value as? FolderValidation.Done)?.error

    val recoveredRuleMissing = recoveredRuleId != null && rules?.none { it.id == recoveredRuleId } == true
    val canSave = canRetrySave && !recoveredRuleMissing && rules != null && (ruleId == null || existingRule != null) &&
        name.isNotBlank() &&
        source.isNotBlank() &&
        destination.isNotBlank() &&
        validation.value != FolderValidation.Pending && folderError == null

    Scaffold(
        topBar = { TopAppBar(title = { Text(if (draft.id == 0L) "Add Rule" else "Edit Rule") }) }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(scrollState)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            Section(title = "Rule details") {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Rule name") }
                )
            }
            Section(title = "Folder locations") {
                DirectoryField(
                    label = "Source folder path",
                    value = source,
                    onBrowse = openSourceBrowser,
                    supportingText = if (isSourceNonPrimarySaf) {
                        "Cloud/SAF folders sync on schedule (30 min) and via Run once."
                    } else {
                        "Tap to pick the folder the files start in."
                    },
                    isError = folderError != null
                )
                Spacer(modifier = Modifier.height(2.dp))
                DirectoryField(
                    label = "Destination folder path",
                    value = destination,
                    onBrowse = openDestinationBrowser,
                    supportingText = if (transferMode == TransferMode.COPY) {
                        "Where matching files should be copied."
                    } else {
                        "Where matching files should be moved."
                    },
                    isError = folderError != null
                )
                if (validation.value == FolderValidation.Pending) {
                    Text("Checking folder access…", style = MaterialTheme.typography.bodySmall)
                }
                if (folderError != null) {
                    Text(
                        text = folderError,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            Section(title = "Transfer options") {
                LabeledDropdownField(
                    label = "Transfer mode",
                    selectedOption = transferMode,
                    options = listOf(TransferMode.MOVE, TransferMode.COPY),
                    optionLabel = ::transferModeLabel,
                    onOptionSelected = { transferMode = it }
                )
                if (shouldShowSafMoveNotice(sourceUri, transferMode, hasAllFilesAccess)) {
                    Text(
                        text = "If another app is still writing a file, later changes can be lost. Wait until it finishes or choose Copy to keep the original.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                ToggleOptionRow(
                    title = "Include subfolders",
                    description = "Include files in nested folders and preserve folder structure",
                    checked = includeSubfolders,
                    onCheckedChange = { includeSubfolders = it }
                )
                Spacer(modifier = Modifier.height(2.dp))
                ToggleOptionRow(
                    title = "Wait for stable files",
                    description = "Transfer after two checks at least 60 seconds apart show the same size and modification time. This may take until the next scan.",
                    checked = waitForStableFiles,
                    onCheckedChange = { waitForStableFiles = it }
                )
                Spacer(modifier = Modifier.height(2.dp))
                LabeledDropdownField(
                    label = "When file exists",
                    selectedOption = conflictPolicy,
                    options = listOf(
                        ConflictPolicy.RENAME,
                        ConflictPolicy.SKIP,
                        ConflictPolicy.OVERWRITE
                    ),
                    optionLabel = ::conflictPolicyLabel,
                    onOptionSelected = { conflictPolicy = it }
                )
                if (showWifiOnly) {
                    Spacer(modifier = Modifier.height(2.dp))
                    ToggleOptionRow(
                        title = "Wi-Fi only (background)",
                        description = "Only run background sync on Wi-Fi. Manual Run once always runs immediately.",
                        checked = wifiOnly,
                        onCheckedChange = { wifiOnly = it }
                    )
                }
            }
            Section(title = "File filters") {
                LabeledDropdownField(
                    label = "File type",
                    selectedOption = fileType,
                    options = FileTypeFilter.entries,
                    optionLabel = { option ->
                        option.name.lowercase(Locale.ROOT)
                            .replaceFirstChar { it.titlecase(Locale.ROOT) }
                    },
                    onOptionSelected = { fileType = it }
                )
                Spacer(modifier = Modifier.height(2.dp))
                OutlinedTextField(
                    value = extensions,
                    onValueChange = { extensions = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Extensions (comma separated)") },
                    supportingText = {
                        val examples = when (fileType) {
                            FileTypeFilter.IMAGE -> "e.g. jpg, png, webp"
                            FileTypeFilter.VIDEO -> "e.g. mp4, mov, mkv"
                            else -> "Leave empty to include all"
                        }
                        Text(examples)
                    }
                )
                if (fileType == FileTypeFilter.IMAGE || fileType == FileTypeFilter.VIDEO) {
                    val normalizedExtensions = extensions
                        .split(",")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    val extensionSummary = if (normalizedExtensions.isEmpty()) {
                        "All ${fileType.name.lowercase(Locale.ROOT)} formats"
                    } else {
                        normalizedExtensions.joinToString(", ") { it.uppercase(Locale.ROOT) }
                    }
                    Text(
                        text = "Selected: $extensionSummary",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Column(
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Status and Automation",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                Text(
                    text = "Keep on to watch the folder in the background.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    enabled = !saving,
                    onClick = onFinished,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Cancel")
                }
                Button(
                    onClick = {
                        if (saving) return@Button
                        previousMaxId = rules?.maxOfOrNull { it.id } ?: 0L
                        saving = true
                        saveError = null
                        viewModel.saveRule(draft, editorKey)
                    },
                    modifier = Modifier.weight(1f),
                    enabled = canSave && !saving
                ) {
                    Text("Save")
                }
            }
            val message = if (recoveredRuleMissing) "This rule was deleted. Your draft is still here." else saveError
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun Section(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold
        )
        content()
    }
}

@Composable
private fun ToggleOptionRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> LabeledDropdownField(
    label: String,
    selectedOption: T,
    options: List<T>,
    optionLabel: (T) -> String,
    onOptionSelected: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded }
    ) {
        OutlinedTextField(
            value = optionLabel(selectedOption),
            onValueChange = {},
            readOnly = true,
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
            label = { Text(label) },
            trailingIcon = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            },
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(optionLabel(option)) },
                    onClick = {
                        onOptionSelected(option)
                        expanded = false
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DirectoryField(
    label: String,
    value: String,
    onBrowse: () -> Unit,
    supportingText: String,
    isError: Boolean = false
) {
    ExposedDropdownMenuBox(
        expanded = false,
        onExpandedChange = {
            onBrowse()
        }
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            isError = isError,
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
            label = { Text(label) },
            supportingText = { Text(supportingText) },
            trailingIcon = {
                Icon(
                    Icons.Default.Folder,
                    contentDescription = "Browse $label"
                )
            },
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
        )
    }
}

private fun transferModeLabel(mode: TransferMode): String = when (mode) {
    TransferMode.MOVE -> "Move (delete original)"
    TransferMode.COPY -> "Copy (keep original)"
}

private fun conflictPolicyLabel(policy: ConflictPolicy): String = when (policy) {
    ConflictPolicy.RENAME -> "Rename (keep both)"
    ConflictPolicy.SKIP -> "Skip"
    ConflictPolicy.OVERWRITE -> "Overwrite"
}

private sealed interface FolderValidation {
    data object Pending : FolderValidation
    data class Done(val error: String?) : FolderValidation
}

internal data class FolderChecks(val source: Boolean = false, val destination: Boolean = false, val overlap: Boolean = false)

internal fun folderChecks(
    saved: RuleEntity?, sourceUri: String?, destinationUri: String?, mode: TransferMode,
    recursive: Boolean, pickedAgain: Boolean
): FolderChecks {
    val sourceChanged = pickedAgain || sourceUri != saved?.sourceUri
    val destinationChanged = pickedAgain || destinationUri != saved?.destinationUri
    return FolderChecks(
        source = sourceUri != null && (sourceChanged || (mode == TransferMode.MOVE && saved?.transferMode != mode)),
        destination = destinationUri != null && destinationChanged,
        overlap = recursive && sourceUri != null && destinationUri != null &&
            (sourceChanged || destinationChanged || saved?.includeSubfolders != true)
    )
}

internal fun shouldShowSafMoveNotice(
    sourceUri: String?,
    transferMode: TransferMode,
    hasAllFilesAccess: Boolean
): Boolean = transferMode == TransferMode.MOVE && EndpointResolver.usesDocumentProvider(sourceUri, hasAllFilesAccess)

internal fun folderGrantError(
    sourceUri: String?, destinationUri: String?, mode: TransferMode, readable: Set<String>, writable: Set<String>
): String? = when {
    sourceUri != null && sourceUri !in readable -> "Select a source folder that grants persistent read access."
    sourceUri != null && mode == TransferMode.MOVE && sourceUri !in writable ->
        "Move needs write access to the source. Choose Copy or select a writable source folder."
    destinationUri != null && (destinationUri !in readable || destinationUri !in writable) ->
        "Select a destination folder that grants persistent read and write access."
    else -> null
}

private fun persistUriPermission(context: Context, uri: Uri) {
    val readWriteFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    try {
        context.contentResolver.takePersistableUriPermission(uri, readWriteFlags)
    } catch (_: SecurityException) {
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // ignore if permission can't be persisted
        }
    }
}
