package com.example.drive_vc.ble

import java.util.UUID

object DriveVcConstants {
    val SERVICE_UUID: UUID = UUID.fromString("00003001-0000-1000-8000-00805f9b34fb")
    val RFCOMM_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    const val MANUFACTURER_ID = 0x03E8 // Drive_VC custom manufacturer ID
    const val L2CAP_MIN_SDK = 29

    const val MAX_ROOM_MEMBERS = 8
    const val AUDIO_SAMPLE_RATE = 16000 // 16kHz audio sample rate for walkie-talkie
    const val AUDIO_FRAME_SIZE_MS = 20 // 20ms frame size
    const val SAMPLES_PER_FRAME = AUDIO_SAMPLE_RATE * AUDIO_FRAME_SIZE_MS / 1000 // 320 samples per frame
}
