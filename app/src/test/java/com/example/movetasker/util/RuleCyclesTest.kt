package com.example.movetasker.util

import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleCyclesTest {
    private fun route(id: Long, from: String, to: String, extensions: String? = null) =
        RuleEntity(id, "route$id", from, to, extensionsFilter = extensions)

    @Test
    fun checksOnlyCyclesThroughThisEnabledRuleWithACommonFileType() {
        val a = route(1, "/a", "/b", "jpg,pdf")
        val b = route(2, "/b", "/c", "jpg,mp4")
        val c = route(3, "/c", "/a", "mp4,pdf")
        assertFalse(RuleCycles.wouldCycle(a, listOf(a, b, c)))
        assertTrue(RuleCycles.wouldCycle(a, listOf(b, c.copy(extensionsFilter = ".JPG"))))
        assertFalse(RuleCycles.wouldCycle(a, listOf(b.copy(enabled = false), c.copy(extensionsFilter = "jpg"))))
        assertFalse(RuleCycles.wouldCycle(route(4, "/x", "/a"), listOf(b, c, a)))
        assertFalse(RuleCycles.wouldCycle(a, listOf(route(1, "/b", "/a"))))
    }

    @Test
    fun honoursFolderAliasesRecursionAndBuiltinFilters() {
        val a = route(1, "/photos", "/storage/emulated/0/out/sub").copy(fileTypeFilter = FileTypeFilter.IMAGE)
        val tree = "content://com.android.externalstorage.documents/tree/primary%3Aout"
        val b = route(2, "Picker label", "/photos", "png").copy(sourceUri = tree, includeSubfolders = true)
        // B writes /photos/sub/p.png, which flat A will never pick up again.
        assertFalse(RuleCycles.wouldCycle(a, listOf(b)))
        val backIntoSubfolder = a.copy(sourcePath = "/photos/sub")
        assertTrue(RuleCycles.wouldCycle(backIntoSubfolder, listOf(b)))
        assertFalse(RuleCycles.wouldCycle(a, listOf(b.copy(includeSubfolders = false))))
        assertFalse(RuleCycles.wouldCycle(a, listOf(b.copy(extensionsFilter = "mp4"))))
        val other = route(1, "/a", "/b").copy(fileTypeFilter = FileTypeFilter.OTHER)
        assertTrue(RuleCycles.wouldCycle(other, listOf(route(2, "/b", "/a", "zip"))))
        assertFalse(RuleCycles.wouldCycle(other, listOf(route(2, "/b", "/a", "pdf"))))
    }

    @Test
    fun preservesRelativeDirectoriesAcrossEveryHopAndDoesNotBlockFiniteChains() {
        val a = route(1, "/a", "/b/archive/year")
        val b = route(2, "/b", "/c").copy(includeSubfolders = true)
        val c = route(3, "/c/archive", "/d").copy(includeSubfolders = true)
        val d = route(4, "/d/year", "/a")
        assertTrue(RuleCycles.wouldCycle(a, listOf(b, c, d)))
        assertFalse(RuleCycles.wouldCycle(a, listOf(b, c, d.copy(sourcePath = "/d/month"))))
        assertFalse(RuleCycles.wouldCycle(a, listOf(b, c, d.copy(destinationPath = "/a/next"))))
        assertFalse(RuleCycles.wouldCycle(a.copy(includeSubfolders = true),
            listOf(b, c, d.copy(destinationPath = "/a/next", includeSubfolders = true))))
    }

    @Test
    fun comparesPrimaryStorageAliasesAndOpaqueProviderIdsWithoutUsingPickerLabels() {
        val a = route(1, "/sdcard/Pictures/./Inbox", "/storage/emulated/0/temp/../Out")
        val b = route(2, "/storage/self/primary/out", "The same folder").copy(
            destinationUri = "content://com.android.externalstorage.documents/tree/primary%3Apictures%2FINBOX")
        assertTrue(RuleCycles.wouldCycle(a, listOf(b)))
        val opaque = "content://sample.documents/tree/arbitrary%3A7"
        val writer = route(1, "/a", "Cloud").copy(destinationUri = opaque)
        val reader = route(2, "New display label", "/a").copy(sourceUri = opaque)
        assertTrue(RuleCycles.wouldCycle(writer, listOf(reader)))
        assertFalse(RuleCycles.wouldCycle(writer, listOf(reader.copy(sourceUri = opaque + "9"))))
    }

    @Test
    fun permitsTwoWayCopyWhenTheNextTransferWouldSkipOrDeduplicate() {
        val a = route(1, "/a", "/b").copy(transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.SKIP)
        val b = route(2, "/b", "/a").copy(transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.SKIP)
        assertFalse(RuleCycles.wouldCycle(a, listOf(b)))
        assertFalse(RuleCycles.wouldCycle(a.copy(conflictPolicy = ConflictPolicy.OVERWRITE),
            listOf(b.copy(conflictPolicy = ConflictPolicy.OVERWRITE))))
        assertTrue(RuleCycles.wouldCycle(a, listOf(b.copy(conflictPolicy = ConflictPolicy.RENAME))))
        assertFalse(RuleCycles.wouldCycle(a, listOf(b.copy(transferMode = TransferMode.MOVE))))
        assertTrue(RuleCycles.wouldCycle(a, listOf(b.copy(transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE))))
    }

    @Test
    fun detectsAlternatingRecursiveRoutesOnlyWhenTheRelativeComponentMatches() {
        val a = route(1, "/a", "/b").copy(includeSubfolders = true)
        val add = route(2, "/b", "/a/x").copy(includeSubfolders = true)
        val remove = route(3, "/b/x", "/a").copy(includeSubfolders = true)
        assertTrue(RuleCycles.wouldCycle(a, listOf(add, remove)))
        assertFalse(RuleCycles.wouldCycle(a, listOf(add, remove.copy(sourcePath = "/b/y"))))
    }

    @Test
    fun aMoveCanEmptyTheSecondCopyTargetOnEveryScan() {
        val first = route(1, "/a", "/b").copy(transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)
        val second = first.copy(id = 2, sourcePath = "/b", destinationPath = "/c")
        val back = route(3, "/c", "/a").copy(conflictPolicy = ConflictPolicy.OVERWRITE)
        for (policy in listOf(ConflictPolicy.OVERWRITE, ConflictPolicy.RENAME)) {
            val rules = listOf(first, second, back.copy(conflictPolicy = policy))
            for (candidate in rules) assertTrue(RuleCycles.wouldCycle(candidate, rules))
        }
        assertFalse(RuleCycles.wouldCycle(first, listOf(second, back.copy(conflictPolicy = ConflictPolicy.SKIP))))
        assertFalse(RuleCycles.wouldCycle(first, listOf(second, back.copy(enabled = false))))
        assertFalse(RuleCycles.wouldCycle(first.copy(extensionsFilter = "jpg"), listOf(second, back.copy(extensionsFilter = "pdf"))))
        val twoWay = second.copy(destinationPath = "/a")
        assertFalse(RuleCycles.wouldCycle(first, listOf(twoWay, back, route(4, "/b", "/elsewhere"))))
    }

    @Test
    fun aRenamedCopyCanPassThroughAMoveThatSkipsTheOriginalName() {
        val copy = route(1, "/a", "/b").copy(transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.RENAME)
        val back = route(2, "/b", "/a").copy(conflictPolicy = ConflictPolicy.SKIP)
        assertTrue(RuleCycles.wouldCycle(copy, listOf(back)))
        assertFalse(RuleCycles.wouldCycle(copy.copy(conflictPolicy = ConflictPolicy.OVERWRITE), listOf(back)))
    }

    @Test
    fun mixedCycleMustReturnToTheSameRelativeDirectory() {
        val first = route(1, "/a", "/b/sub").copy(transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.SKIP)
        val second = first.copy(id = 2, sourcePath = "/b", destinationPath = "/c", includeSubfolders = true)
        val back = route(3, "/c/sub", "/a").copy(conflictPolicy = ConflictPolicy.OVERWRITE)
        assertTrue(RuleCycles.wouldCycle(first, listOf(second, back)))
        assertFalse(RuleCycles.wouldCycle(first, listOf(second, back.copy(sourcePath = "/c/other"))))
    }
}
