package com.example.drive_vc.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.session.MediaSession
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.drive_vc.MainActivity
import com.example.drive_vc.R
import com.example.drive_vc.manager.PttKeyHandler
import com.example.drive_vc.manager.PttState
import com.example.drive_vc.manager.RoomSessionStatus
import com.example.drive_vc.manager.VoiceRoomManager
import com.example.drive_vc.manager.VoiceRoomUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class VoiceRoomForegroundService : Service() {

    private val serviceJob = Job()
    private val scope = CoroutineScope(Dispatchers.Main + serviceJob)

    private var mediaSession: MediaSession? = null
    private var isForegroundStarted = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        setupMediaSession()

        val manager = VoiceRoomManager.getInstance(this)
        scope.launch {
            manager.uiState.collect { state ->
                if (state.status == RoomSessionStatus.HOSTING ||
                    state.status == RoomSessionStatus.CONNECTED ||
                    state.status == RoomSessionStatus.CONNECTING ||
                    state.status == RoomSessionStatus.AUTHENTICATING
                ) {
                    updateNotification(state)
                } else if (state.status == RoomSessionStatus.IDLE ||
                    state.status == RoomSessionStatus.DISCONNECTED ||
                    state.status == RoomSessionStatus.ERROR
                ) {
                    stopForegroundService()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_SERVICE
        val manager = VoiceRoomManager.getInstance(this)

        when (action) {
            ACTION_START_SERVICE -> {
                startForegroundWithNotification(manager.uiState.value)
            }
            ACTION_STOP_SERVICE -> {
                stopForegroundService()
            }
            ACTION_TOGGLE_MUTE -> {
                manager.toggleMute()
            }
            ACTION_TOGGLE_PTT -> {
                manager.togglePtt()
            }
            ACTION_LEAVE_ROOM -> {
                manager.leaveRoom()
                stopForegroundService()
            }
            Intent.ACTION_MEDIA_BUTTON -> {
                if (intent != null) {
                    val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (keyEvent != null) {
                        PttKeyHandler.handleKeyEvent(keyEvent, manager)
                    }
                }
            }
        }

        return START_STICKY
    }

    private fun setupMediaSession() {
        try {
            val session = MediaSession(this, "DriveVcVoiceRoomSession")
            session.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val keyEvent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    }
                    if (keyEvent != null) {
                        return PttKeyHandler.handleKeyEvent(keyEvent, VoiceRoomManager.getInstance(this@VoiceRoomForegroundService))
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
            })
            session.isActive = true
            mediaSession = session
        } catch (e: Exception) {
            Log.e(TAG, "Error setting up MediaSession", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Drive_VC Active Voice Room",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ongoing notification for Drive_VC active voice room session"
                setSound(null, null)
                enableVibration(false)
            }
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotification(state: VoiceRoomUiState) {
        val notification = buildNotification(state)
        if (!isForegroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                try {
                    startForeground(NOTIFICATION_ID, notification, serviceType)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed startForeground with service types, fallback", e)
                    startForeground(NOTIFICATION_ID, notification)
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundStarted = true
        } else {
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(state: VoiceRoomUiState) {
        val notification = buildNotification(state)
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(state: VoiceRoomUiState): Notification {
        val roomName = state.currentRoom?.name ?: "Drive_VC Room"
        val userAlias = state.userAlias.ifEmpty { "Driver" }
        val statusText = when (state.status) {
            RoomSessionStatus.HOSTING -> "Hosting"
            RoomSessionStatus.CONNECTED -> "Connected"
            RoomSessionStatus.CONNECTING -> "Connecting..."
            RoomSessionStatus.AUTHENTICATING -> "Authenticating..."
            else -> "Active"
        }
        val pttText = when (state.pttState) {
            PttState.TALKING -> "TALKING 🎙️"
            PttState.MUTED -> "MUTED 🔇"
            PttState.LISTENING -> "LISTENING 🎧"
        }
        val memberCount = state.members.size

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val mutePendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceRoomForegroundService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pttPendingIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, VoiceRoomForegroundService::class.java).apply { action = ACTION_TOGGLE_PTT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val leavePendingIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, VoiceRoomForegroundService::class.java).apply { action = ACTION_LEAVE_ROOM },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteButtonTitle = if (state.isMuted) "Unmute" else "Mute"
        val pttButtonTitle = if (state.isPttPressed) "Release PTT" else "Press PTT"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Drive_VC: $roomName ($statusText)")
            .setContentText("Alias: $userAlias | Status: $pttText | Members: $memberCount")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_media_play, pttButtonTitle, pttPendingIntent)
            .addAction(android.R.drawable.ic_lock_silent_mode, muteButtonTitle, mutePendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Leave Room", leavePendingIntent)
            .build()
    }

    private fun stopForegroundService() {
        if (isForegroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForegroundStarted = false
        }
        stopSelf()
    }

    override fun onDestroy() {
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "VoiceRoomForegroundService"
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "drive_vc_voice_channel"

        const val ACTION_START_SERVICE = "com.example.drive_vc.action.START_SERVICE"
        const val ACTION_STOP_SERVICE = "com.example.drive_vc.action.STOP_SERVICE"
        const val ACTION_TOGGLE_MUTE = "com.example.drive_vc.action.TOGGLE_MUTE"
        const val ACTION_LEAVE_ROOM = "com.example.drive_vc.action.LEAVE_ROOM"
        const val ACTION_TOGGLE_PTT = "com.example.drive_vc.action.TOGGLE_PTT"

        fun startService(context: Context) {
            val intent = Intent(context, VoiceRoomForegroundService::class.java).apply {
                action = ACTION_START_SERVICE
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, VoiceRoomForegroundService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            context.startService(intent)
        }
    }
}
