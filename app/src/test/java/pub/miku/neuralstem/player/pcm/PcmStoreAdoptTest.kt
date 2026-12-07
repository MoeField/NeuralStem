package pub.miku.neuralstem.player.pcm

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

/** 追加：adopt 与"正在进行的 Decoding"的时序回归（审查发现的真问题）。 */
class PcmStoreAdoptRaceTest {
    private lateinit var cacheDir: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("pcm-adopt-race").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        cacheDir.deleteRecursively()
    }

    private fun source(key: String = "race-1") = SourceDescriptor(
        cacheKey = key,
        displayName = key,
        kind = SourceDescriptor.Kind.LOCAL_FILE,
        sizeBytes = 100,
        lastModifiedMs = 1L,
    )

    private fun writeWav(dir: File, name: String = "w.wav"): File {
        val f = File(dir, name)
        WavWriter(f, 2, 44_100).use { it.append(FloatArray(4096)) }
        return f
    }

    @Test
    fun adopt_during_decoding_keeps_adopted_file() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseDecode = kotlinx.coroutines.CompletableDeferred<Unit>()
        val store = PcmStore(
            cacheDir, scope,
            PcmStore.PcmDecoder { _, output, _ ->
                started.complete(Unit)
                releaseDecode.await()   // 卡在"解码中"
                WavWriter(output, 2, 44_100).use { it.append(FloatArray(2048)) }
                PcmArtifact(output, output.length(), 1L, 44_100, 2, 1024L)
            },
        )
        val session = store.prepare(source())!!
        started.await()          // 确认已进入 Decoding
        val src = writeWav(File(cacheDir, "adopt-src").apply { mkdirs() })
        val adopted = store.adopt(source(), src)
        assertNotNull("adopt 应成功登记", adopted)

        releaseDecode.complete(Unit)
        // ★v0.4.6：必须带超时。若 `fail()` 回归成"从 entries 反查 session"，此时 entry
        //   已被 adopt 换成 Ready → session 永不完成 → 裸 await 会挂死整个套件
        //   （CI 表现为 45 分钟 job 超时，而不是一条红）。
        assertNull(withTimeout(2_000) { session.await() })

        // 关键断言：adopt 登记的文件不能被旧解码器删掉。
        assertTrue("adopt 文件必须仍在", adopted!!.file.exists())
        val ready = store.prepare(source())!!.await()
        assertNotNull("adopt 后 prepare 应命中", ready)
        assertEquals(adopted.file, ready!!.file)
    }
}

/** 追加：adopt 与"正在进行的 Decoding"在**失败路径**上的时序（session 不得挂起）。 */
class PcmStoreAdoptFailRaceTest {
    private lateinit var cacheDir: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("pcm-adopt-fail-race").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        scope.cancel()
        cacheDir.deleteRecursively()
    }

    private fun source(key: String = "fail-race-1") = SourceDescriptor(
        cacheKey = key,
        displayName = key,
        kind = SourceDescriptor.Kind.LOCAL_FILE,
        sizeBytes = 100,
        lastModifiedMs = 1L,
    )

    private fun writeWav(dir: File, name: String = "w.wav"): File {
        val f = File(dir, name)
        WavWriter(f, 2, 44_100).use { it.append(FloatArray(4096)) }
        return f
    }

    @Test
    fun adopt_during_decoding_failure_ends_session_without_hang() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseDecode = kotlinx.coroutines.CompletableDeferred<Unit>()
        val store = PcmStore(
            cacheDir, scope,
            PcmStore.PcmDecoder { _, _, _ ->
                started.complete(Unit)
                releaseDecode.await()   // 卡在"解码中"
                null                    // 然后解码失败
            },
        )
        val session = store.prepare(source())!!
        started.await()
        val adopted = store.adopt(source(), writeWav(File(cacheDir, "adopt-src").apply { mkdirs() }))
        assertNotNull("adopt 应成功登记", adopted)

        releaseDecode.complete(Unit)
        // 关键：旧解码失败后，prepare 发出的 session 必须结束（返回 null），不能永久挂起。
        val result = withTimeout(2_000) { session.await() }
        assertNull(result)
        assertTrue("adopt 文件必须仍在", adopted!!.file.exists())
    }
}
