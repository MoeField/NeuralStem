package pub.miku.neuralstem.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.4.24 Phase 4：glue 层序列测试。
 * 用真实的两个纯函数 [resolveTracksSnapshotAction] / [tracksSnapshotSessionMode]
 * 模拟 PlayerViewModel.applyTracksSnapshot 对 phase 序列的 session.mode 影响。
 */
class TracksSnapshotGlueTest {
    private val track = PlayerViewModel.TrackUiState(id = "vocals", label = "人声", uri = "file:///v.wav")
    private val two = listOf(track, track.copy(id = "accompaniment", label = "伴奏", uri = "file:///a.wav"))

    private fun apply(mode: SessionMode, phase: MultiTrackPhase?, tracks: List<PlayerViewModel.TrackUiState>): SessionMode =
        tracksSnapshotSessionMode(resolveTracksSnapshotAction(phase, tracks), tracks) ?: mode

    @Test
    fun `loading keeps optimistic multi and duplicate active snapshots are idempotent`() {
        var mode: SessionMode = SessionMode.MultiTrack("vocals", listOf("vocals", "accompaniment"))
        mode = apply(mode, MultiTrackPhase.LOADING, emptyList())
        assertTrue("LOADING 必须保留乐观多轨态", mode is SessionMode.MultiTrack)

        repeat(3) { mode = apply(mode, MultiTrackPhase.ACTIVE, two) }
        assertEquals(SessionMode.MultiTrack("primary", listOf("vocals", "accompaniment")), mode)

        mode = apply(mode, MultiTrackPhase.INACTIVE, emptyList())
        assertEquals(SessionMode.Single, mode)
    }

    @Test
    fun `missing phase and active-with-empty-tracks never write mode`() {
        val multi = SessionMode.MultiTrack("vocals", listOf("vocals", "accompaniment"))
        assertEquals(multi, apply(multi, null, emptyList()))
        assertEquals(multi, apply(multi, MultiTrackPhase.ACTIVE, emptyList()))

        val single = SessionMode.Single
        assertEquals(single, apply(single, MultiTrackPhase.LOADING, emptyList()))
        assertEquals(single, apply(single, null, two))
    }

    @Test
    fun `single to loading to active ends multi then inactive back single`() {
        var mode: SessionMode = SessionMode.Single
        mode = apply(mode, MultiTrackPhase.LOADING, emptyList())
        assertEquals(SessionMode.Single, mode)   // 尚未确认，不抢跑成多轨
        mode = apply(mode, MultiTrackPhase.ACTIVE, two)
        assertEquals(SessionMode.MultiTrack("primary", listOf("vocals", "accompaniment")), mode)
        mode = apply(mode, MultiTrackPhase.INACTIVE, emptyList())
        assertEquals(SessionMode.Single, mode)
    }
}
