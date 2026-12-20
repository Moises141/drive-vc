package com.example.drive_vc.ui.navigation

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

sealed interface AppRoute : NavKey {
    @Serializable
    data object RoomList : AppRoute

    @Serializable
    data object CreateRoom : AppRoute

    @Serializable
    data class InRoom(val roomId: String = "") : AppRoute
}
