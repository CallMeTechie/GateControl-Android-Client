package com.gatecontrol.android.tv.cameras

import com.gatecontrol.android.door.DoorApi
import com.gatecontrol.android.door.DoorResult
import com.gatecontrol.android.door.HomeCamera
import com.gatecontrol.android.door.HomeCameraList
import com.gatecontrol.android.door.HomeCameraSettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TvCameraListTest {

    private fun cam(id: String) = HomeCamera(id, "Kamera $id", null, null, "ok", true, "h264", HomeCameraSettings("motion", emptyList(), null, "main", false), null, null)

    private val garten = cam("c00000000000000a")
    private fun ok(vararg cams: HomeCamera, supported: Boolean = true) = DoorResult.Ok(HomeCameraList(supported, null, 10, cams.toList()))

    @Test
    fun `an answer is the list - also an empty one`() {
        val s = TvCameraList.after(ok(garten), TvCameraListState())
        assertEquals(listOf(garten), s.cameras)
        assertEquals(TvCamerasLoad.Loaded, s.load)
        assertNull(TvCameraList.line(s))
        val none = TvCameraList.after(ok(), TvCameraListState())
        assertEquals(TvCamerasLine.NONE, TvCameraList.line(none))
        assertEquals(TvCamerasLine.NONE, TvCameraList.line(TvCameraList.after(ok(garten, supported = false), TvCameraListState())))
    }

    @Test
    fun `no right or an older plugin is a real answer - nothing to show`() {
        for (http in listOf(403, 404)) {
            val s = TvCameraList.after(DoorResult.Failed("not_found", http), TvCameraListState(listOf(garten), TvCamerasLoad.Loaded))
            assertEquals(emptyList<HomeCamera>(), s.cameras)
            assertEquals(TvCamerasLine.NONE, TvCameraList.line(s))
        }
    }

    @Test
    fun `no answer at the start is not "no cameras" - it says not reachable and keeps a known list`() {
        // the case of the report: asked once while the network / VPN came up → before: „Keine Kameras im Heimnetz für dich.“
        val first = TvCameraList.after(DoorResult.Offline, TvCameraListState())
        assertEquals(TvCamerasLoad.Failed(DoorApi.CODE_OFFLINE), first.load)
        assertEquals(TvCamerasLine.UNREACHABLE, TvCameraList.line(first))
        val limited = TvCameraList.after(DoorResult.Failed("rate_limited", 429), TvCameraListState())
        assertEquals(TvCamerasLoad.Failed("rate_limited"), limited.load)
        assertEquals(TvCamerasLine.UNREACHABLE, TvCameraList.line(limited))
        // a known list stays when a later ask fails
        val kept = TvCameraList.after(DoorResult.Failed("http_502", 502), TvCameraListState(listOf(garten), TvCamerasLoad.Loaded))
        assertEquals(listOf(garten), kept.cameras)
        assertNull(TvCameraList.line(kept))
        // then the answer comes
        assertEquals(listOf(garten), TvCameraList.after(ok(garten), first).cameras)
    }

    @Test
    fun `before the first answer it says loading`() {
        assertEquals(TvCamerasLine.LOADING, TvCameraList.line(TvCameraListState()))
    }

    @Test
    fun `new tries come soon, then less often`() {
        assertEquals(5_000L, TvCameraList.retryInMs(1))
        assertEquals(15_000L, TvCameraList.retryInMs(2))
        assertEquals(60_000L, TvCameraList.retryInMs(4))
        assertEquals(60_000L, TvCameraList.retryInMs(40))
    }
}
