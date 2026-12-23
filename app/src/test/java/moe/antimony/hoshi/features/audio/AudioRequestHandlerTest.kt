package moe.antimony.hoshi.features.audio

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URLEncoder
import java.nio.file.Files

class AudioRequestHandlerTest {
    @Test
    fun ankiconnectAndroidLocalAudioUrlIsFetchedAsExternalJsonSource() {
        val filesDir = Files.createTempDirectory("hoshi-audio-request").toFile()
        var fetchedTarget: String? = null
        val handler = AudioRequestHandler(
            localAudioRepository = LocalAudioRepository(filesDir),
            settings = { AudioSettings(audioSources = listOf(AudioSource("AnkiConnect", AudioSettings.LocalAudioUrl))) },
            fetchRemoteAudioList = { target ->
                fetchedTarget = target
                """{"type":"audioSourceList","audioSources":[{"name":"nhk16","url":"http://localhost:8765/localaudio/nhk16/yomu.mp3"}]}""".toByteArray()
            },
        )
        val target = "http://localhost:8765/localaudio/get/?term=%E8%AA%AD%E3%82%80&reading=%E3%82%88%E3%82%80"

        val body = handler.handleAudioRequestBody("https://hoshi.local/audio?url=${target.urlEncodeForQuery()}")

        assertEquals(target, fetchedTarget)
        assertEquals(
            """{"type":"audioSourceList","audioSources":[{"name":"nhk16","url":"http://localhost:8765/localaudio/nhk16/yomu.mp3"}]}""",
            body?.toString(Charsets.UTF_8),
        )
    }

    @Test
    fun wordAudioComesFromTheFirstEnabledSourceThatHasARecording() {
        val asked = mutableListOf<String>()
        fun source(host: String, enabled: Boolean = true) =
            AudioSource(host, "https://$host.example/?term={term}&reading={reading}", isEnabled = enabled)
        val handler = AudioRequestHandler(
            localAudioRepository = LocalAudioRepository(Files.createTempDirectory("hoshi-audio-request").toFile()),
            settings = {
                AudioSettings(audioSources = listOf(source("off", enabled = false), source("down"), source("empty"), source("good"), source("unused")))
            },
            fetchRemoteAudioList = { target ->
                asked += target
                when {
                    "//down." in target -> throw java.io.IOException("offline")
                    "//empty." in target -> """{"type":"audioSourceList","audioSources":[]}"""
                    else -> """{"type":"audioSourceList","audioSources":[{"name":"a","url":"https://good.example/a.mp3"}]}"""
                }.toByteArray()
            },
        )

        assertEquals("https://good.example/a.mp3", handler.findWordAudio("読む", "よ む"))
        assertEquals(
            listOf("down", "empty", "good").map { "https://$it.example/?term=%E8%AA%AD%E3%82%80&reading=%E3%82%88%20%E3%82%80" },
            asked,
        )
    }

    @Test
    fun builtInLocalAudioResponseCanReturnOpusUrl() {
        val filesDir = Files.createTempDirectory("hoshi-audio-request").toFile()
        val handler = AudioRequestHandler(
            localAudioRepository = LocalAudioRepository(filesDir),
            settings = { AudioSettings().withLocalAudioEnabled(true) },
            findLocalAudio = { term, reading ->
                assertEquals("食べる", term)
                assertEquals("たべる", reading)
                LocalAudioEntry(
                    source = "nhk16",
                    expression = "食べる",
                    reading = "たべる",
                    file = "audio/20170823122755.opus",
                )
            },
        )
        val target = "hoshi-local-audio-source://get/?term=%E9%A3%9F%E3%81%B9%E3%82%8B&reading=%E3%81%9F%E3%81%B9%E3%82%8B"

        val body = handler.handleAudioRequestBody("https://hoshi.local/audio?url=${target.urlEncodeForQuery()}")

        assertEquals(
            """{"type":"audioSourceList","audioSources":[{"name":"nhk16","url":"hoshi-local-audio://nhk16/audio%2F20170823122755.opus"}]}""",
            body?.toString(Charsets.UTF_8),
        )
    }

    @Test
    fun builtInLocalAudioResponseUsesConfiguredSourceOrderFromRepository() {
        val filesDir = Files.createTempDirectory("hoshi-audio-request").toFile()
        val handler = AudioRequestHandler(
            localAudioRepository = LocalAudioRepository(filesDir),
            settings = { AudioSettings().withLocalAudioEnabled(true) },
            findLocalAudio = { _, _ ->
                LocalAudioResolver.resolve(
                    term = "食べる",
                    reading = "たべる",
                    sourceOrder = listOf("forvo", "nhk16"),
                    rows = listOf(
                        LocalAudioEntry(source = "nhk16", expression = "食べる", reading = "たべる", file = "audio/nhk.mp3"),
                        LocalAudioEntry(source = "forvo", expression = "食べる", reading = "たべる", file = "audio/forvo.mp3"),
                    ),
                )
            },
        )
        val target = "hoshi-local-audio-source://get/?term=%E9%A3%9F%E3%81%B9%E3%82%8B&reading=%E3%81%9F%E3%81%B9%E3%82%8B"

        val body = handler.handleAudioRequestBody("https://hoshi.local/audio?url=${target.urlEncodeForQuery()}")

        assertEquals(
            """{"type":"audioSourceList","audioSources":[{"name":"forvo","url":"hoshi-local-audio://forvo/audio%2Fforvo.mp3"}]}""",
            body?.toString(Charsets.UTF_8),
        )
    }

    @Test
    fun onlyEnabledAudioListTemplatesCanStartARequest() {
        val handler = AudioRequestHandler(
            localAudioRepository = LocalAudioRepository(Files.createTempDirectory("hoshi-audio-request").toFile()),
            settings = { AudioSettings() },
            fetchRemoteAudioList = { error("Unconfigured source was requested") },
        )
        val url = "https://example.org/audio/list?term=book".urlEncodeForQuery()
        val body = handler.handleAudioRequestBody("https://hoshi.local/audio?url=$url")
        assertEquals("""{"type":"audioSourceList","audioSources":[]}""", body?.decodeToString())
    }

    private fun String.urlEncodeForQuery(): String =
        URLEncoder.encode(this, Charsets.UTF_8.name())
}
