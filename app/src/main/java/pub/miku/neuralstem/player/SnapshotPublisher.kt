package pub.miku.neuralstem.player

import android.os.Bundle
import android.os.Handler
import androidx.media3.session.MediaSession
import org.json.JSONArray
import org.json.JSONObject

/**
 * v0.3.1 Step 2：MediaSession 快照推送。
 *
 * 从 `PlaybackService` 抽出的单一职责类：只做**去抖 + extras 合并 + 200ms 进度**，
 * 不持有业务状态（数据由 [snapshot] 回调提供，Service/Coordinator 决定内容）。
 *
 * 硬约束（原实现语义，不可丢）：
 * - `request()` 去抖成一帧一次；
 * - 每次写 extras 都基于 `session.sessionExtras` 复制（P2-5，避免抹掉另一条通道的 key）；
 * - 进度 tick 每 200ms 自循环，并在多轨时回调 [onTick]（门面对齐）。
 */
internal class SnapshotPublisher(
    private val handler: Handler,
    private val session: () -> MediaSession?,
    private val eqJson: () -> String,
    private val onTick: () -> Unit,
    /** v0.4.24：显式多轨阶段（INACTIVE / LOADING / ACTIVE），每次快照必写。 */
    private val phase: () -> MultiTrackPhase,
    private val snapshot: () -> SnapshotData?,
) {

    /** 一次快照的数据；null 表示当前不是多轨（只回传 EQ）。 */
    class SnapshotData(
        val tracksJson: String,
        val originalUri: String?,
        val originalTitle: String?,
        val speed: Float,
        val pitchRate: Float,
        val mixPosMs: Long,
        val mixDurMs: Long,
        val mixPlaying: Boolean,
        val mixEnded: Boolean,
    )

    private val requestRunnable = Runnable { pushNow() }

    /** 去抖请求：一帧内多次调用只推一次。 */
    fun request() {
        handler.removeCallbacks(requestRunnable)
        handler.post(requestRunnable)
    }

    /** 立即推送（保持原 `pushTracksSnapshot()` 的同步语义）。 */
    fun pushNow() {
        val s = session() ?: return
        // P2-5：基于现有 extras 复制，避免整体替换抹掉 KEY_MIX_*。
        val extras = Bundle(s.sessionExtras ?: Bundle())
        val p = phase()
        // ★v0.4.24 Phase 2：阶段**永远**写；tracks / 混音数据只在 ACTIVE 时有效。
        //   旧协议只有 tracksJson 的 null / "[]" / 非空三态，LOADING（active=false 但
        //   loadPending=true）与 INACTIVE 都是 null，只能靠猜 → 乐观态被打回原曲。
        extras.putString(MultiTrackSession.KEY_MT_PHASE, p.name)
        val d = if (p == MultiTrackPhase.ACTIVE) snapshot() else null
        if (d != null) {
            extras.putString(MultiTrackSession.KEY_TRACKS_JSON, d.tracksJson)
            extras.putString(MultiTrackSession.KEY_ORIGINAL_URI, d.originalUri ?: "")
            extras.putString(MultiTrackSession.KEY_ORIGINAL_TITLE, d.originalTitle ?: "")
            extras.putFloat(MultiTrackSession.KEY_SPEED, d.speed)
            extras.putFloat(MultiTrackSession.KEY_PITCH_RATE, d.pitchRate)
        } else {
            // ★v0.4.22：非多轨时必须**显式删除**上次多轨的键。
            //   旧实现只复制旧 Bundle 不写 —— 退出多轨后 sessionExtras 里仍留着
            //   旧 tracksJson / originalUri / mix 进度；新 VM（Activity 重建）下一次
            //   任意 extras 推送就会把旧多轨当当前态（isMultiTrack=true、假多轨波形）。
            clearMultiSnapshotKeys(extras)
        }
        extras.putString(MultiTrackSession.KEY_EQ_JSON, eqJson())
        s.setSessionExtras(extras)
    }

    /** 多轨进度推送：混音器位置/时长/播放态/曲尾。 */
    private val progressRunnable = object : Runnable {
        override fun run() {
            val s = session()
            val d = if (phase() == MultiTrackPhase.ACTIVE) snapshot() else null
            if (d != null) {
                val b = Bundle(s?.sessionExtras ?: Bundle())
                b.putLong(MultiTrackSession.KEY_MIX_POS_MS, d.mixPosMs)
                b.putLong(MultiTrackSession.KEY_MIX_DUR_MS, d.mixDurMs)
                b.putBoolean(MultiTrackSession.KEY_MIX_PLAYING, d.mixPlaying)
                b.putBoolean(MultiTrackSession.KEY_MIX_ENDED, d.mixEnded)
                s?.setSessionExtras(b)
                onTick()
            } else {
                // 最后一次 tick 与 exit 的 pushNow 竞态时，也不能留下旧 mix 快照。
                val cur = s?.sessionExtras
                if (cur != null && (
                        cur.containsKey(MultiTrackSession.KEY_TRACKS_JSON) ||
                            cur.containsKey(MultiTrackSession.KEY_MIX_POS_MS)
                        )
                ) {
                    val b = Bundle(cur)
                    clearMultiSnapshotKeys(b)
                    s?.setSessionExtras(b)
                }
            }
            handler.postDelayed(this, PROGRESS_MS)
        }
    }

    fun startProgress() {
        handler.removeCallbacks(progressRunnable)
        handler.post(progressRunnable)
    }

    fun stopProgress() {
        handler.removeCallbacks(progressRunnable)
    }

    companion object {
        private const val PROGRESS_MS = 200L

        /** 一次多轨会话写进 sessionExtras 的全部键；退出时必须一起删。 */
        private fun clearMultiSnapshotKeys(extras: Bundle) {
            extras.remove(MultiTrackSession.KEY_TRACKS_JSON)
            extras.remove(MultiTrackSession.KEY_ORIGINAL_URI)
            extras.remove(MultiTrackSession.KEY_ORIGINAL_TITLE)
            extras.remove(MultiTrackSession.KEY_SPEED)
            extras.remove(MultiTrackSession.KEY_PITCH_RATE)
            extras.remove(MultiTrackSession.KEY_MIX_POS_MS)
            extras.remove(MultiTrackSession.KEY_MIX_DUR_MS)
            extras.remove(MultiTrackSession.KEY_MIX_PLAYING)
            extras.remove(MultiTrackSession.KEY_MIX_ENDED)
        }

        /** 轨道快照 JSON（纯函数，便于 JVM 测试）。 */
        internal fun buildTracksJson(
            tracks: List<MultiTrackController.Track>,
            soloTrackId: String?,
        ): String {
            val arr = JSONArray()
            tracks.forEach { t ->
                arr.put(
                    JSONObject().apply {
                        put("id", t.id)
                        put("label", t.label)
                        put("volume", t.volume.toDouble())
                        put("muted", t.muted)
                        put("solo", soloTrackId == t.id)
                        put("uri", t.uri.toString())
                    },
                )
            }
            return arr.toString()
        }
    }
}
