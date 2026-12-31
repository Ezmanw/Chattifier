package com.ethan.localagent.engine

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ethan.localagent.data.ModelEntry
import com.ethan.localagent.data.Prefs
import com.ethan.localagent.data.defaultContext
import com.ethan.localagent.hf.HuggingFace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LoadErrorsTest {
    private fun npu(file: String) = ModelEntry("i", "n", fileName = file, path = "/x", sizeBytes = 1, npuSoc = "SM8750")

    @Test fun `NPU memory comes from the file name`() {
        assertEquals(4096, npu("gemma-4-E2B-it-v3_Qualcomm_SM8750.litertlm").npuContext)
        assertEquals(16384, npu("gemma-4-E2B-it-v3_Qualcomm_SM8750_4k-16k.litertlm").npuContext)
    }

    @Test fun `the NPU failure says what to do`() {
        val e = LoadErrors.explain(RuntimeException("INTERNAL: failed\n└ Failed to create invocation context"), npu("a"))
        assertTrue(e, "Failed to create invocation context" in e && "Models tab" in e && "└" !in e)
    }

    @Test fun `the voice reads whole sentences, never tiny ones alone`() {
        val b = StringBuilder("Sure! A black hole is very heavy. It pulls")
        assertEquals("Sure! A black hole is very heavy.", RealtimeSession.takeSentence(b))
        assertEquals(null, RealtimeSession.takeSentence(b))
        assertEquals("It pulls", b.toString())
    }

    @Test fun `only driver lines are kept from the log`() {
        assertEquals("QnnDsp error 1002", LoadErrors.pick("W/View(12): slow\nE/QNN(12): QnnDsp error 1002\nE/QNN(12): QnnDsp error 1002"))
    }

    @Test fun `phones with more RAM get more memory, and a choice sticks`() = runBlocking {
        assertEquals(listOf(4096, 8192, 16384), listOf(5L, 7L, 15L).map { defaultContext(it shl 30) })
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        val auto = prefs.current().contextTokens
        prefs.update { it.copy(temperature = .5f) }
        assertEquals(auto, prefs.current().contextTokens)
        prefs.update { it.copy(contextTokens = 2048) }
        assertEquals(2048, prefs.current().contextTokens)
    }

    @Test fun `the pinned download uses its commit`() {
        val f = HuggingFace.suggestions("SM8750").first().task().files.first()
        assertTrue("/resolve/2687ca17/" in HuggingFace.resolveUrl("r", f.path, f.revision))
    }
}
