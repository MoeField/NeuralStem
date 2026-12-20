package pub.miku.neuralstem.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 多轨快照三态判别模型测试。
 * 锁住 8f56995（null 快照不清多轨态）与 3c81716（edge 切轨）修复后的语义：
 * - null（快照缺失）→ KEEP（保持现有多轨态）
 * - 空 JSON `[]` / `""`（显式空快照）→ CLEAR（清空）
 * - 非空 tracks → SET_MULTI（置多轨）
 */
class TracksSnapshotActionTest {

    private val track = PlayerViewModel.TrackUiState(
        id = "vocals",
        label = "人声",
        uri = "file:///v.wav",
    )

    @Test
    fun `null 快照保持现有多轨态`() {
        assertEquals(TracksSnapshotAction.KEEP, resolveTracksSnapshotAction(null, emptyList()))
    }

    @Test
    fun `空 JSON 清空多轨态`() {
        assertEquals(TracksSnapshotAction.CLEAR, resolveTracksSnapshotAction("[]", emptyList()))
        assertEquals(TracksSnapshotAction.CLEAR, resolveTracksSnapshotAction("", emptyList()))
    }

    @Test
    fun `非空 tracks 置多轨`() {
        assertEquals(TracksSnapshotAction.SET_MULTI, resolveTracksSnapshotAction("[...]", listOf(track)))
    }

    @Test
    fun `KEEP 快照不能改写会话模式`() {
        // v0.4.22 回归：旧实现对 KEEP 也 syncMode(Single)，随后 withDerived()
        // 把 UI 的 isMultiTrack 打回 false —— 播放着多轨、开关却显示原曲。
        assertNull(tracksSnapshotSessionMode(TracksSnapshotAction.KEEP, emptyList()))
    }

    @Test
    fun `SET_MULTI 建立多轨模式 CLEAR 回到单轨`() {
        assertEquals(
            SessionMode.MultiTrack("primary", listOf("vocals")),
            tracksSnapshotSessionMode(TracksSnapshotAction.SET_MULTI, listOf(track)),
        )
        assertEquals(
            SessionMode.Single,
            tracksSnapshotSessionMode(TracksSnapshotAction.CLEAR, emptyList()),
        )
    }
}
