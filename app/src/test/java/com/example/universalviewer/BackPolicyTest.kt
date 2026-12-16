package com.example.universalviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class BackPolicyTest {

    private fun layer(name: String, active: Boolean, log: MutableList<String> = ArrayList()) =
        BackLayer(name, { active }, { log += name })

    @Test fun noActiveLayerMeansTheViewerCloses() {
        assertNull(BackPolicy.resolve(emptyList()))
        assertNull(BackPolicy.resolve(listOf(layer("sheet", false), layer("search", false))))
    }

    @Test fun theTopMostActiveLayerIsDismissedFirst() {
        val sheet = layer("sheet", true)
        val search = layer("search", true)
        val selection = layer("selection", true)
        // Order of the list is the priority: sheet → search → selection.
        assertSame(sheet, BackPolicy.resolve(listOf(sheet, search, selection)))
        assertSame(search, BackPolicy.resolve(listOf(layer("sheet", false), search, selection)))
        assertSame(selection, BackPolicy.resolve(listOf(layer("sheet", false), layer("search", false), selection)))
    }

    @Test fun layersAreEvaluatedOnEveryPress() {
        var searchOpen = true
        val log = ArrayList<String>()
        val layers = listOf(BackLayer("search", { searchOpen }, { searchOpen = false; log += "closed search" }))
        BackPolicy.resolve(layers)!!.dismiss()
        assertEquals(listOf("closed search"), log)
        assertNull("second Back must close the viewer", BackPolicy.resolve(layers))
    }

    @Test fun aTaskRootIsRemovedFromRecentsOtherwiseJustFinished() {
        assertEquals(CloseMode.FINISH_AND_REMOVE_TASK, BackPolicy.closeMode(isTaskRoot = true))
        assertEquals(CloseMode.FINISH, BackPolicy.closeMode(isTaskRoot = false))
    }
}
