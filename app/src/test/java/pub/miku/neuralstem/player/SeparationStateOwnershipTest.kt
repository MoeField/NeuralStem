package pub.miku.neuralstem.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v0.4.24 / D-3：分离开关关闭时，PlayerViewModel 曾绕过 Domain 直接
 * `SeparationRepository.cancel()` —— 违反 J1「只有一个写者」。
 * 现在取消/挂载只能走 SeparationDomain 的事件；VM 不得再引用 repo。
 */
class SeparationStateOwnershipTest {
    @Test
    fun playerViewModel_does_not_reference_separation_repository() {
        val f = File("src/main/java/pub/miku/neuralstem/player/PlayerViewModel.kt")
        assertTrue("找不到 ${f.absolutePath}（测试工作目录变了？）", f.exists())
        assertFalse(
            "PlayerViewModel 不应直接触碰 SeparationRepository —— 经 SeparationDomain 事件",
            f.readText().contains("SeparationRepository"),
        )
    }
}
