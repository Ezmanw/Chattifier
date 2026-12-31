package com.ethan.localagent.engine

import android.app.Application
import com.ethan.localagent.data.Attachment
import com.ethan.localagent.data.AttachmentKind
import com.ethan.localagent.util.Media
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * A real spoken conversation. Off unless RT_URL points at a running LFM3-Audio server and RT_DIR
 * holds q1_16.wav ("What is the capital of France?") and q2_16.wav ("And which river runs through that city?").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RealtimeLiveTest {
    @Test fun `it hears, answers out loud, remembers, and can be interrupted`() {
        val url = System.getenv("RT_URL"); val dir = System.getenv("RT_DIR")
        assumeTrue(url != null && dir != null)
        val s = RealtimeSession(OkHttpClient(), url!!, { true }, { "" }, "You are talking out loud with the user. Reply in one or two short sentences.", { "male" })
        fun ask(n: Int) = Turn.User("", listOf(Attachment(AttachmentKind.AUDIO, "$dir/q${n}_16.wav", "speech")))
        runBlocking {
            withTimeout(200_000) {
                for ((n, word) in listOf(1 to "Paris", 2 to "Seine")) {
                    val t0 = System.currentTimeMillis(); var firstAudio = 0L
                    val chunks = mutableListOf<ReplyChunk>()
                    s.send(ask(n)).collect { c -> if (c.audio != null && firstAudio == 0L) firstAudio = System.currentTimeMillis() - t0; chunks += c }
                    val text = chunks.joinToString("") { it.text }
                    val audio = chunks.mapNotNull { it.audio }
                    val seconds = audio.sumOf { it.size } / 24_000f
                    File(dir, "result.txt").appendText("turn $n: \"$text\" speech=${seconds}s firstAudio=${firstAudio}ms total=${System.currentTimeMillis() - t0}ms rate=${chunks.first { it.audio != null }.audioSampleRate}\n")
                    val pcm = ByteArray(audio.sumOf { it.size } * 2); var i = 0
                    audio.forEach { a -> a.forEach { v -> val x = (v * 32767).toInt(); pcm[i++] = x.toByte(); pcm[i++] = (x shr 8).toByte() } }
                    Media.writeWav(File(dir, "a$n.wav"), pcm, 24_000)
                    assertTrue(text, word in text)
                    assertTrue("$seconds s", seconds > .5f)
                }
                // Interrupt a reply as soon as it starts, then ask again: nothing old may leak in.
                s.send(ask(2)).first { it.audio != null || it.text.isNotEmpty() }
                s.cancel()
                val again = s.send(ask(1)).toList().joinToString("") { it.text }
                File(dir, "result.txt").appendText("after interrupt: \"$again\"\n")
                assertTrue(again, "Paris" in again)
            }
        }
        s.close()
    }
}
