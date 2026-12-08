package com.example.movetasker.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EndpointOverlapTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun detectsIdenticalLocalFoldersRegardlessOfIncludeSubfolders() {
        val errorNoSub = EndpointResolver.checkOverlapError(
            sourcePath = "/storage/emulated/0/Download",
            sourceUri = null,
            destPath = "/storage/emulated/0/Download/",
            destUri = null,
            includeSubfolders = false
        )
        val errorWithSub = EndpointResolver.checkOverlapError(
            sourcePath = "/storage/emulated/0/Download",
            sourceUri = null,
            destPath = "/storage/emulated/0/Download",
            destUri = null,
            includeSubfolders = true
        )
        assertNotNull(errorNoSub)
        assertNotNull(errorWithSub)
    }

    @Test
    fun respectsLocalPathBoundaries() {
        // A2 is NOT inside A
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "/storage/emulated/0/A",
                sourceUri = null,
                destPath = "/storage/emulated/0/A2",
                destUri = null,
                includeSubfolders = true
            )
        )

        // A/sub IS inside A when includeSubfolders = true
        assertNotNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "/storage/emulated/0/A",
                sourceUri = null,
                destPath = "/storage/emulated/0/A/sub",
                destUri = null,
                includeSubfolders = true
            )
        )

        // A/sub is allowed when includeSubfolders = false
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "/storage/emulated/0/A",
                sourceUri = null,
                destPath = "/storage/emulated/0/A/sub",
                destUri = null,
                includeSubfolders = false
            )
        )

        // Reverse direction: moving A/sub into ancestor A IS rejected when includeSubfolders = true
        assertNotNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "/storage/emulated/0/A/sub",
                sourceUri = null,
                destPath = "/storage/emulated/0/A",
                destUri = null,
                includeSubfolders = true
            )
        )

        // Reverse direction: moving A/sub into ancestor A is allowed when includeSubfolders = false
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "/storage/emulated/0/A/sub",
                sourceUri = null,
                destPath = "/storage/emulated/0/A",
                destUri = null,
                includeSubfolders = false
            )
        )
    }

    @Test
    fun respectsSafDocIdBoundariesAndRootContainment() {
        val rootUri = "content://com.example.rsaf.documents/tree/root%3A"
        val aUri = "content://com.example.rsaf.documents/tree/root%3Aa"
        val abUri = "content://com.example.rsaf.documents/tree/root%3Aab"
        val aSubUri = "content://com.example.rsaf.documents/tree/root%3Aa%2Fb"
        val subUri = "content://com.example.rsaf.documents/tree/root%3Asub"
        val otherRootUri = "content://com.example.rsaf.documents/tree/other%3Aa%2Fb"
        val otherAuthorityUri = "content://com.other.provider.documents/tree/root%3Aa%2Fb"

        // root:ab is NOT inside root:a
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/a",
                sourceUri = aUri,
                destPath = "root/ab",
                destUri = abUri,
                includeSubfolders = true
            )
        )

        // root:a/b IS inside root:a when includeSubfolders = true
        assertNotNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/a",
                sourceUri = aUri,
                destPath = "root/a/b",
                destUri = aSubUri,
                includeSubfolders = true
            )
        )

        // root:a/b is allowed when includeSubfolders = false
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/a",
                sourceUri = aUri,
                destPath = "root/a/b",
                destUri = aSubUri,
                includeSubfolders = false
            )
        )

        // root:sub IS inside root:
        assertNotNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root",
                sourceUri = rootUri,
                destPath = "root/sub",
                destUri = subUri,
                includeSubfolders = true
            )
        )

        // Reverse direction: root:a/b -> root:a and root:sub -> root: rejected when includeSubfolders = true
        assertNotNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/a/b",
                sourceUri = aSubUri,
                destPath = "root/a",
                destUri = aUri,
                includeSubfolders = true
            )
        )
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/a/b",
                sourceUri = aSubUri,
                destPath = "root/a",
                destUri = aUri,
                includeSubfolders = false
            )
        )
        assertNotNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/sub",
                sourceUri = subUri,
                destPath = "root",
                destUri = rootUri,
                includeSubfolders = true
            )
        )
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/sub",
                sourceUri = subUri,
                destPath = "root",
                destUri = rootUri,
                includeSubfolders = false
            )
        )

        // Identical SAF URI always rejected
        assertNotNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/a",
                sourceUri = aUri,
                destPath = "root/a",
                destUri = aUri,
                includeSubfolders = false
            )
        )

        // Different root volume or different authority never overlaps
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/a",
                sourceUri = aUri,
                destPath = "other/a/b",
                destUri = otherRootUri,
                includeSubfolders = true
            )
        )
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "root/a",
                sourceUri = aUri,
                destPath = "root/a/b",
                destUri = otherAuthorityUri,
                includeSubfolders = true
            )
        )
    }

    @Test
    fun detectsOverlapBetweenPrimarySafUriAndLocalPath() {
        val primaryDownloadUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload"
        assertNotNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "/storage/emulated/0/Download",
                sourceUri = primaryDownloadUri,
                destPath = "/storage/emulated/0/Download/Archive",
                destUri = null,
                includeSubfolders = true
            )
        )
        assertNotNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "/storage/emulated/0/Download/Archive",
                sourceUri = null,
                destPath = "/storage/emulated/0/Download",
                destUri = primaryDownloadUri,
                includeSubfolders = true
            )
        )
        assertNull(
            EndpointResolver.checkOverlapError(
                sourcePath = "/storage/emulated/0/Download/Archive",
                sourceUri = null,
                destPath = "/storage/emulated/0/Download",
                destUri = primaryDownloadUri,
                includeSubfolders = false
            )
        )
    }

    @Test
    fun checkOverlapErrorWorksOnStorageEndpointInstances() {
        val parent = tempFolder.newFolder("parent")
        val child = parent.resolve("child").apply { mkdirs() }
        val sibling = tempFolder.newFolder("parent2")

        val parentEp = LocalStorageEndpoint(parent)
        val childEp = LocalStorageEndpoint(child)
        val siblingEp = LocalStorageEndpoint(sibling)

        assertNotNull(EndpointResolver.checkOverlapError(parentEp, parentEp, includeSubfolders = false))
        assertNotNull(EndpointResolver.checkOverlapError(parentEp, childEp, includeSubfolders = true))
        assertNull(EndpointResolver.checkOverlapError(parentEp, childEp, includeSubfolders = false))
        assertNotNull(EndpointResolver.checkOverlapError(childEp, parentEp, includeSubfolders = true))
        assertNull(EndpointResolver.checkOverlapError(childEp, parentEp, includeSubfolders = false))
        assertNull(EndpointResolver.checkOverlapError(parentEp, siblingEp, includeSubfolders = true))
    }

    @Test
    fun classifiesPrimaryAndNonPrimarySafUris() {
        assertFalse(EndpointResolver.isNonPrimarySafUri(null))
        assertFalse(EndpointResolver.isNonPrimarySafUri(""))
        assertFalse(
            EndpointResolver.isNonPrimarySafUri(
                "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera"
            )
        )
        assertTrue(
            EndpointResolver.isNonPrimarySafUri(
                "content://com.android.externalstorage.documents/tree/1234-5678%3ADCIM"
            )
        )
        assertTrue(
            EndpointResolver.isNonPrimarySafUri(
                "content://com.example.rsaf.documents/tree/gdrive%3ABackup"
            )
        )
    }
}
