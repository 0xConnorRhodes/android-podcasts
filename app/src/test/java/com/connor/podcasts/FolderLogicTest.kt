package com.connor.podcasts

import com.connor.podcasts.data.PodcastFolder
import com.connor.podcasts.data.HomeItem
import com.connor.podcasts.data.listViewItems
import com.connor.podcasts.data.orderedFolderSlugs
import com.connor.podcasts.data.orderedHomeItems
import org.junit.Assert.assertEquals
import org.junit.Test

class FolderLogicTest {
    private val folders = listOf(PodcastFolder("b", "Beta"), PodcastFolder("a", "alpha"))
    private val slugs = listOf("s1", "s2", "s3", "s4")
    private val assign = mapOf("s2" to "b", "s3" to "b")
    @Test fun homeInterleavesStoredOrderAndAppendsMissing() {
        val items = orderedHomeItems(slugs, folders, assign, listOf("p:s4", "f:b"))
        assertEquals(listOf("p:s4", "f:b", "f:a", "p:s1"), items.map { it.key })
    }
    @Test fun folderOrderStoredThenAppend() {
        assertEquals(listOf("s3", "s2"), orderedFolderSlugs("b", slugs, assign, listOf("s3")))
    }
    @Test fun listPinsFoldersAlphabeticalThenUnfiled() {
        val items = listViewItems(slugs, folders, assign, emptyList())
        assertEquals(listOf("f:a", "f:b", "p:s1", "p:s4"), items.map { it.key })
    }
    @Test fun filedPodcastNotAtHomeTopLevel() {
        val items = orderedHomeItems(slugs, folders, assign, emptyList())
        assertEquals(false, items.any { it.key == "p:s2" })
    }
}
