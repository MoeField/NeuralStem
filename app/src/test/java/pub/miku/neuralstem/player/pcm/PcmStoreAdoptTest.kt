package pub.miku.neuralstem.player.pcm

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import pub.miku.neuralstem.spike.WavWriter

/** v0.4.5：`PcmStore.adopt` 是波形"一次解码两用"的新入口，必须覆盖。 */
class PcmStoreAdoptTest {

    private lateinit var cacheDir: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("pcm-adopt-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        cacheDir.deleteRecursively()
    }

    private fun source(key: String = "adopt-1") = SourceDescriptor(
        cacheKey = key,
        displayName = key,
        kind = SourceDescriptor.Kind.LOCAL_FILE,
        sizeBytes = 100,
        lastModifiedMs = 1L,
    )

    private fun decoder() = PcmStore.PcmDecoder { _, output, _ ->
        WavWriter(output, 2, 44_100).use { it.append(FloatArray(2048)) }
        PcmArtifact(output, output.length(), 1L, 44_100, 2, 1024L)
    }

    /** 写一个合法的 16-bit stereo WAV。 */
    private fun writeWav(dir: File, name: String = "src.wav"): File {
        val f = File(dir, name)
        WavWriter(f, 2, 44_100).use { it.append(FloatArray(4096)) }
        return f
    }

    @Test
    fun adopt_complete_wav_registers_cache_hit() = runBlocking {
        val store = PcmStore(cacheDir, scope, decoder())
        val src = writeWav(File(cacheDir, "in").apply { mkdirs() })
        val artifact = store.adopt(source(), src)
        assertNotNull(artifact)
        assertTrue(artifact!!.file.exists())
        // adopt 后 prepare 应命中缓存（不再解码 → decoder 不会被调用）。
        val session = store.prepare(source())
        assertNotNull(session)
        val ready = session!!.await()
        assertNotNull(ready)
        assertEquals(artifact.file, ready!!.file)
    }

    @Test
    fun adopt_garbage_rejected_and_not_registered() = runBlocking {
        val store = PcmStore(cacheDir, scope, decoder())
        val bad = File(cacheDir, "bad.wav")
        bad.writeBytes(ByteArray(100) { 0x41 })
        assertNull(store.adopt(source(), bad))
        // 未登记：prepare 应走解码器（返回合法 WAV）。
        val session = store.prepare(source())
        val decoded = session!!.await()
        assertNotNull(decoded)
        assertEquals(0L, decoded!!.sizeBytes % 4)
    }

    @Test
    fun adopt_overwrites_existing_ready_entry() = runBlocking {
        val store = PcmStore(cacheDir, scope, decoder())
        val first = writeWav(File(cacheDir, "a").apply { mkdirs() }, "a.wav")
        val a1 = store.adopt(source(), first)
        val second = writeWav(File(cacheDir, "b").apply { mkdirs() }, "b.wav")
        val a2 = store.adopt(source(), second)
        assertNotNull(a1)
        assertNotNull(a2)
        assertTrue(a2!!.file.exists())
        // 第二次 adopt 覆盖后仍可命中。
        val ready = store.prepare(source())!!.await()
        assertNotNull(ready)
    }
}
