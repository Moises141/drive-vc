package com.example.drive_vc.transport

import android.bluetooth.BluetoothSocket
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/**
 * Minimal stream abstraction over [BluetoothSocket] so [HostServer] and
 * [ClientConnection] can be unit-tested with piped/in-memory streams.
 */
interface TransportSocket : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
    val remoteAddress: String
}

class BluetoothTransportSocket(
    private val socket: BluetoothSocket
) : TransportSocket {
    override val inputStream: InputStream
        get() = socket.inputStream

    override val outputStream: OutputStream
        get() = socket.outputStream

    override val remoteAddress: String
        get() = socket.remoteDevice?.address ?: ""

    override fun close() {
        socket.close()
    }
}
