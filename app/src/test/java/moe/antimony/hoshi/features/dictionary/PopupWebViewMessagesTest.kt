package moe.antimony.hoshi.features.dictionary

import de.manhhao.hoshi.LookupResult
import de.manhhao.hoshi.TermResult
import moe.antimony.hoshi.features.audio.AudioPlaybackMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupWebViewMessagesTest {

    @Test
    fun dictionaryImageMimeTypeMatchesIosImageHandler() {
        assertTrue(dictionaryImageMimeType("icons/arrow.svg") == "image/svg+xml")
        assertTrue(dictionaryImageMimeType("photo.PNG") == "image/png")
        assertTrue(dictionaryImageMimeType("image.jpeg") == "image/jpeg")
        assertTrue(dictionaryImageMimeType("unknown.bin") == "application/octet-stream")
    }

    @Test
    fun parsesPopupButtonFramesFromBridgeJson() {
        val frames = popupButtonFramesFromMessageJson(
            """
                {
                  "name": "buttonFrames",
                  "body": [
                    {"kind":"audio","entryIndex":0,"x":12.5,"y":20,"width":28,"height":28,"state":"error","enabled":true},
                    {"kind":"mine","entryIndex":1,"x":45,"y":21,"width":28,"height":28,"state":"duplicate","enabled":false},
                    {"kind":"bogus","entryIndex":2,"x":1,"y":1,"width":28,"height":28}
                  ]
                }
            """.trimIndent(),
        )

        assertEquals(2, frames.size)
        assertEquals(PopupButtonKind.Audio, frames[0].kind)
        assertEquals(PopupButtonState.Error, frames[0].state)
        assertTrue(frames[0].enabled)
        assertEquals(PopupButtonKind.Mine, frames[1].kind)
        assertEquals(PopupButtonState.Duplicate, frames[1].state)
        assertFalse(frames[1].enabled)
    }

    @Test
    fun ignoresInvalidPopupButtonFrames() {
        val frames = popupButtonFramesFromMessageJson(
            """
                {
                  "name": "buttonFrames",
                  "body": [
                    {"kind":"audio","entryIndex":0,"x":12,"y":20,"width":0,"height":28},
                    {"kind":"mine","entryIndex":-1,"x":45,"y":21,"width":28,"height":28},
                    {"kind":"audio","entryIndex":2,"x":45,"y":21,"width":28,"height":28}
                  ]
                }
            """.trimIndent(),
        )

        assertEquals(1, frames.size)
        assertEquals(PopupButtonKind.Audio, frames.single().kind)
        assertEquals(2, frames.single().entryIndex)
        assertEquals(PopupButtonState.Default, frames.single().state)
        assertTrue(frames.single().enabled)
    }

    @Test
    fun popupButtonActionsCallIosStyleJavascriptEntryPoints() {
        assertEquals("playEntryAudio(3)", PopupButtonKind.Audio.actionScript(3))
        assertEquals("mineEntryAtIndex(4)", PopupButtonKind.Mine.actionScript(4))
    }

    @Test
    fun queuedMessagesInvokeUpdatedCallbacksForCurrentGeneration() {
        val staleCalls = mutableListOf<String>()
        val updatedCalls = mutableListOf<String>()
        val evaluated = mutableListOf<String>()
        val queue = ArrayDeque<() -> Unit>()
        val dispatcher = PopupCallbackDispatcher(
            enqueue = { queue.addLast(it) },
            clearQueue = { queue.clear() },
        )
        val redirectResult = LookupResult(
            "読む",
            "読む",
            emptyArray(),
            TermResult("読む", "よむ", "", emptyArray(), emptyArray(), emptyArray()),
            0,
        )
        val holder = PopupWebViewCallbackHolder(
            callbacks = PopupWebViewCallbacks(
                onOpenLink = { staleCalls += "openLink:$it" },
                onTapOutside = { staleCalls += "tapOutside" },
                onSwipeDismiss = { staleCalls += "swipeDismiss" },
                onScroll = { staleCalls += "scroll" },
                onPlayWordAudio = { url, _ -> staleCalls += "audio:$url" },
                onDuplicateCheck = { expr, reply -> staleCalls += "dup:$expr"; reply(false) },
                onMineEntry = { _, reply -> staleCalls += "mine"; reply(false) },
                onTextSelected = { sel, reply -> staleCalls += "select:${sel.text}"; reply(null) },
                onLookupRedirect = { listOf(redirectResult) },
                onLookupRedirected = { staleCalls += "redirect:$it" },
            ),
            generation = 7L,
        )
        val bridge = PopupWebViewBridge(
            webView = null,
            callbackHolder = holder,
            evaluatePopup = { script, _ -> evaluated += script },
            callbackDispatcher = dispatcher,
        )

        bridge.postMessage("""{"name":"openLink","body":"https://example.org","documentGeneration":7}""")
        bridge.postMessage("""{"name":"tapOutside","documentGeneration":7}""")
        bridge.postMessage("""{"name":"swipeDismiss","documentGeneration":7}""")
        bridge.postMessage("""{"name":"popupScrolled","documentGeneration":7}""")
        bridge.postMessage("""{"name":"playWordAudio","body":{"url":"https://audio.example/a.mp3","mode":"interrupt"},"documentGeneration":7}""")
        bridge.postMessage("""{"name":"playWordAudio","body":{"url":"https://audio.example/b.mp3","mode":"duck","automatic":true},"documentGeneration":7}""")
        bridge.postMessage("""{"name":"duplicateCheck","id":"1","body":"読む","documentGeneration":7}""")
        bridge.postMessage("""{"name":"mineEntry","id":"2","body":{"expression":"読む"},"documentGeneration":7}""")
        bridge.postMessage("""{"name":"textSelected","body":{"text":"読む","sentence":"本を読む","rect":{"x":1,"y":2,"width":3,"height":4}},"documentGeneration":7}""")
        assertEquals(1, bridge.lookupRedirect("読む", 7L))

        holder.callbacks = PopupWebViewCallbacks(
            onOpenLink = { updatedCalls += "openLink:$it" },
            onTapOutside = { updatedCalls += "tapOutside" },
            onSwipeDismiss = { updatedCalls += "swipeDismiss" },
            onScroll = { updatedCalls += "scroll" },
            onPronunciation = { updatedCalls += "automatic:$it" },
            onPlayWordAudio = { url, mode -> updatedCalls += "audio:$url:${mode == AudioPlaybackMode.Interrupt}" },
            onDuplicateCheck = { expr, reply -> updatedCalls += "dup:$expr"; reply(true) },
            onMineEntry = { _, reply -> updatedCalls += "mine"; reply(true) },
            onTextSelected = { sel, reply -> updatedCalls += "select:${sel.text}"; reply(2) },
            onLookupRedirect = { listOf(redirectResult) },
            onLookupRedirected = { updatedCalls += "redirect:$it" },
        )

        while (queue.isNotEmpty()) queue.removeFirst().invoke()

        assertEquals(emptyList<String>(), staleCalls)
        assertEquals(
            listOf(
                "openLink:https://example.org",
                "tapOutside",
                "swipeDismiss",
                "scroll",
                "audio:https://audio.example/a.mp3:true",
                "automatic:false",
                "audio:https://audio.example/b.mp3:false",
                "automatic:true",
                "dup:読む",
                "mine",
                "select:読む",
                "redirect:1",
            ),
            updatedCalls,
        )
        assertTrue(evaluated.any { it.contains("resolveMessage(\"1\", true)") })
        assertTrue(evaluated.any { it.contains("resolveMessage(\"2\", true)") })
        assertTrue(evaluated.any { it.contains("highlightSelection(2)") })
    }
}
