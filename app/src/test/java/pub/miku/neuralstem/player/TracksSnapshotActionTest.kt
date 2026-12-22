package pub.miku.neuralstem.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * v0.4.24 Phase 2：快照按**显式 MultiTrackPhase** 判定，不再用 tracksJson 的
 * null / "[]" / 非空三态猜谜。
 */
class TracksSnapshotActionTest {

    private val track = PlayerViewModel.TrackUiState(
        id = "vocals",
        label = "人声",
        uri = "file:///v.wav",
    )

    @Test
    fun `ACTIVE 且 tracks 非空 → SET_MULTI`() {
        assertEquals(
            TracksSnapshotAction.SET_MULTI,
            resolveTracksSnapshotAction(MultiTrackPhase.ACTIVE, listOf(track)),
        )
    }

    @Test
    fun `INACTIVE → CLEAR`() {
        assertEquals(
            TracksSnapshotAction.CLEAR,
            resolveTracksSnapshotAction(MultiTrackPhase.INACTIVE, emptyList()),
        )
        assertEquals(
            TracksSnapshotAction.CLEAR,
            resolveTracksSnapshotAction(MultiTrackPhase.INACTIVE, listOf(track)),
        )
    }

    @Test
    fun `LOADING 不动现状（保留乐观多轨态，不闪回原曲）`() {
        assertEquals(
            TracksSnapshotAction.KEEP,
            resolveTracksSnapshotAction(MultiTrackPhase.LOADING, listOf(track)),
        )
        assertEquals(
            TracksSnapshotAction.KEEP,
            resolveTracksSnapshotAction(MultiTrackPhase.LOADING, emptyList()),
        )
        assertNull(tracksSnapshotSessionMode(TracksSnapshotAction.KEEP, emptyList()))
    }

    @Test
    fun `缺 phase 保持现状`() {
        assertEquals(
            TracksSnapshotAction.KEEP,
            resolveTracksSnapshotAction(null, listOf(track)),
        )
        assertEquals(
            TracksSnapshotAction.KEEP,
            resolveTracksSnapshotAction(null, emptyList()),
        )
    }

    @Test
    fun `ACTIVE 空 tracks 不当退出`() {
        assertEquals(
            TracksSnapshotAction.KEEP,
            resolveTracksSnapshotAction(MultiTrackPhase.ACTIVE, emptyList()),
        )
    }

    @Test
    fun `parse phase 只接受已知枚举名`() {
        assertEquals(MultiTrackPhase.ACTIVE, parseMultiTrackPhase("ACTIVE"))
        assertEquals(MultiTrackPhase.LOADING, parseMultiTrackPhase("LOADING"))
        assertEquals(MultiTrackPhase.INACTIVE, parseMultiTrackPhase("INACTIVE"))
        assertNull(parseMultiTrackPhase(null))
        assertNull(parseMultiTrackPhase(""))
        assertNull(parseMultiTrackPhase("bogus"))
    }

    @Test
    fun `session mode 映射`() {
        assertEquals(
            SessionMode.MultiTrack("primary", listOf("vocals")),
            tracksSnapshotSessionMode(TracksSnapshotAction.SET_MULTI, listOf(track)),
        )
        assertEquals(
            SessionMode.Single,
            tracksSnapshotSessionMode(TracksSnapshotAction.CLEAR, emptyList()),
        )
        assertNull(tracksSnapshotSessionMode(TracksSnapshotAction.KEEP, listOf(track)))
    }
}
