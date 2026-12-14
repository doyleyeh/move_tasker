package com.example.movetasker.ui

import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.movetasker.MoveTaskerApplication
import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.viewmodel.RulesViewModel
import com.example.movetasker.viewmodel.recoverEditorSave
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StableRuleSettingsTest {
    @Test
    fun saveAndEditRulePersistsStabilityPreference() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MoveTaskerApplication>()
        val repository = app.repository
        val viewModel = RulesViewModel(app)
        val name = "Stability-" + UUID.randomUUID()
        val source = File(app.cacheDir, "$name/in").path
        val destination = File(app.cacheDir, "$name/out").path

        try {
            viewModel.saveRule(RuleEntity(name = name, sourcePath = source, destinationPath = destination,
                fileTypeFilter = FileTypeFilter.ALL, enabled = false))
            val created = withTimeout(10_000) {
                repository.getRules().mapNotNull { rules -> rules.find { it.name == name } }.first()
            }
            assertFalse(created.waitForStableFiles)

            val observed = viewModel.observeRule(created.id).filterNotNull()
            fun saveEdit(mode: TransferMode, waitForStableFiles: Boolean) {
                viewModel.saveRule(created.copy(transferMode = mode, waitForStableFiles = waitForStableFiles))
            }

            saveEdit(TransferMode.MOVE, true)
            withTimeout(10_000) { observed.first { it.waitForStableFiles } }
            saveEdit(TransferMode.COPY, true)
            val changedMode = withTimeout(10_000) { observed.first { it.transferMode == TransferMode.COPY } }
            assertTrue(changedMode.waitForStableFiles)

            saveEdit(TransferMode.COPY, false)
            val disabled = withTimeout(10_000) { observed.first { !it.waitForStableFiles } }
            assertEquals(TransferMode.COPY, disabled.transferMode)
        } finally {
            viewModel.viewModelScope.cancel()
            repository.getRules().first().find { it.name == name }?.let { repository.deleteRule(it) }
        }
    }

    @Test
    fun restoredDraftUpdatesCommittedRuleOnce() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<MoveTaskerApplication>()
        val firstViewModel = RulesViewModel(app)
        val recreatedViewModel = RulesViewModel(app)
        val editorKey = UUID.randomUUID().toString()
        val name = "Recovered-" + editorKey
        val draft = RuleEntity(name = name, sourcePath = File(app.cacheDir, "$name/in").path,
            destinationPath = File(app.cacheDir, "$name/out").path, enabled = false,
            waitForStableFiles = true, extensionsFilter = "  jpg ")
        val previousMaxId = app.repository.getRules().first().maxOfOrNull { it.id } ?: 0L
        try {
            val request = firstViewModel.saveRule(draft, editorKey)
            assertSame(request, firstViewModel.pendingEditorSave(editorKey))
            assertNull(request.await())
            assertNull(recreatedViewModel.pendingEditorSave(editorKey))
            val recovered = recoverEditorSave(draft, previousMaxId, app.repository.getRules().first())
            val existingId = requireNotNull(recovered.existingId)
            val saved = app.repository.getRuleById(existingId)!!
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val activeMove = async {
                app.repository.withCurrentRule(saved) {
                    entered.complete(Unit)
                    release.await()
                }
            }
            entered.await()
            val edit = try {
                recreatedViewModel.saveRule(draft.copy(id = existingId, waitForStableFiles = false), editorKey).also {
                    assertSame(it, recreatedViewModel.pendingEditorSave(editorKey))
                    assertFalse(it.isCompleted)
                }
            } finally {
                release.complete(Unit)
            }
            activeMove.await()
            assertNull(edit.await())
            val row = app.repository.getRules().first().single { it.name == name }
            assertEquals(existingId, row.id)
            assertFalse(row.waitForStableFiles)
        } finally {
            firstViewModel.viewModelScope.cancel()
            recreatedViewModel.viewModelScope.cancel()
            app.repository.getRules().first().filter { it.name == name }.forEach { app.repository.deleteRule(it) }
        }
    }
}
