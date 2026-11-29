package com.gatecontrol.android.tv.cameras

import com.gatecontrol.android.door.DoorApi
import com.gatecontrol.android.door.DoorResult
import com.gatecontrol.android.door.HomeCamera
import com.gatecontrol.android.door.HomeCameraList

/** Where the list of home cameras stands (page "Kameras", start row, doorbell camera). */
sealed interface TvCamerasLoad {
    /** Not asked yet / asking. */
    data object Loading : TvCamerasLoad

    /** The server answered: [TvCameraListState.cameras] is what this person sees (may be empty). */
    data object Loaded : TvCamerasLoad

    /** No answer or an error ([code]: e.g. „offline“, „http_429“): the list is not known, a new try follows. */
    data class Failed(val code: String) : TvCamerasLoad
}

/** The list and how it was got. */
data class TvCameraListState(val cameras: List<HomeCamera> = emptyList(), val load: TvCamerasLoad = TvCamerasLoad.Loading)

/**
 * What an answer of `GET cameras/home` means for the TV. Pure, unit-tested.
 *
 * Before, every answer but „OK“ and 403 / 404 left the list as it was — empty at the start — and nobody asked again:
 * a TV that asked while its network or VPN was still coming up (after a restart, from standby) showed
 * „Keine Kameras im Heimnetz für dich.“ until the app was started anew, though the person does see cameras.
 */
object TvCameraList {
    /** New tries after a failure: soon, then less often (ms). */
    private val RETRY_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L)

    fun after(result: DoorResult<HomeCameraList>, before: TvCameraListState): TvCameraListState = when (result) {
        is DoorResult.Ok -> TvCameraListState(if (result.value.supported) result.value.cameras else emptyList(), TvCamerasLoad.Loaded)
        // an older plugin (no such route) or no right (any more): nothing to show — a real answer
        is DoorResult.Failed -> if (result.http == 403 || result.http == 404) TvCameraListState(emptyList(), TvCamerasLoad.Loaded)
        else before.copy(load = TvCamerasLoad.Failed(result.code))
        DoorResult.Offline, DoorResult.NotConfigured -> before.copy(load = TvCamerasLoad.Failed(DoorApi.CODE_OFFLINE))
    }

    /** The wait before try number [failures] + 1 after [failures] failures in a row. */
    fun retryInMs(failures: Int): Long = RETRY_MS[(failures - 1).coerceIn(0, RETRY_MS.lastIndex)]

    /**
     * The page shows the list (cameras known) or a line: still loading, not reachable (a new try follows) or —
     * only after a real answer — „Keine Kameras im Heimnetz für dich.“
     */
    fun line(state: TvCameraListState): TvCamerasLine? = when {
        state.cameras.isNotEmpty() -> null
        state.load is TvCamerasLoad.Loaded -> TvCamerasLine.NONE
        state.load is TvCamerasLoad.Failed -> TvCamerasLine.UNREACHABLE
        else -> TvCamerasLine.LOADING
    }
}

enum class TvCamerasLine { LOADING, UNREACHABLE, NONE }
