package com.example.drive_vc

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.drive_vc.manager.PttKeyHandler
import com.example.drive_vc.manager.RoomSessionStatus
import com.example.drive_vc.manager.VoiceRoomManager
import com.example.drive_vc.ui.components.PinDialog
import com.example.drive_vc.ui.navigation.AppRoute
import com.example.drive_vc.ui.screens.CreateRoomScreen
import com.example.drive_vc.ui.screens.InRoomScreen
import com.example.drive_vc.ui.screens.RoomListScreen
import com.example.drive_vc.ui.theme.Drive_vcTheme

class MainActivity : ComponentActivity() {

    private lateinit var voiceRoomManager: VoiceRoomManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        voiceRoomManager = VoiceRoomManager.getInstance(applicationContext)
        enableEdgeToEdge()
        setContent {
            Drive_vcTheme {
                DriveVcApp(
                    voiceRoomManager = voiceRoomManager
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        val state = voiceRoomManager.uiState.value
        // If background scanning is NOT enabled and we're not in an active room, stop scanning to save battery
        if (!state.backgroundScanEnabled && state.status == RoomSessionStatus.SCANNING) {
            voiceRoomManager.stopScanning()
        } else if (state.backgroundScanEnabled && state.status == RoomSessionStatus.SCANNING) {
            // If background scan IS enabled, switch to low-power scan mode while app is in background
            voiceRoomManager.stopScanning()
            voiceRoomManager.startScanning(lowPower = true)
        }
    }

    override fun onStart() {
        super.onStart()
        val state = voiceRoomManager.uiState.value
        // When coming back to foreground, switch to low-latency scan if scanning
        if (state.isScanning) {
            voiceRoomManager.stopScanning()
            voiceRoomManager.startScanning(lowPower = false)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && PttKeyHandler.isPttKeyEvent(keyCode)) {
            val manager = VoiceRoomManager.getInstance(this)
            if (PttKeyHandler.handleKeyEvent(event, manager)) {
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && PttKeyHandler.isPttKeyEvent(keyCode)) {
            val manager = VoiceRoomManager.getInstance(this)
            if (PttKeyHandler.handleKeyEvent(event, manager)) {
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }
}

@Composable
fun DriveVcApp(
    voiceRoomManager: VoiceRoomManager,
    modifier: Modifier = Modifier
) {
    val uiState by voiceRoomManager.uiState.collectAsStateWithLifecycle()
    var currentRoute by remember { mutableStateOf<AppRoute>(AppRoute.RoomList) }
    val snackbarHostState = remember { SnackbarHostState() }
    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        voiceRoomManager.onBluetoothEnableResult(result.resultCode == Activity.RESULT_OK)
    }

    LaunchedEffect(uiState.requestEnableBluetooth) {
        if (uiState.requestEnableBluetooth) {
            voiceRoomManager.consumeBluetoothEnableRequest()
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
    }

    // Auto navigate based on session status
    LaunchedEffect(uiState.status) {
        when (uiState.status) {
            RoomSessionStatus.HOSTING, RoomSessionStatus.CONNECTED -> {
                val roomId = uiState.currentRoom?.id ?: ""
                currentRoute = AppRoute.InRoom(roomId)
            }
            RoomSessionStatus.IDLE, RoomSessionStatus.DISCONNECTED -> {
                if (currentRoute is AppRoute.InRoom) {
                    currentRoute = AppRoute.RoomList
                }
            }
            else -> {}
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = modifier.fillMaxSize()
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (currentRoute) {
                AppRoute.RoomList -> {
                    RoomListScreen(
                        uiState = uiState,
                        onStartScan = { voiceRoomManager.startScanning() },
                        onStopScan = { voiceRoomManager.stopScanning() },
                        onJoinRoom = { discoveredRoom ->
                            voiceRoomManager.joinRoom(discoveredRoom)
                        },
                        onCreateRoomClick = {
                            currentRoute = AppRoute.CreateRoom
                        },
                        onRegenerateAlias = {
                            voiceRoomManager.setCustomUserAlias(
                                com.example.drive_vc.model.AliasGenerator.generateAlias()
                            )
                        },
                        onCustomAliasChanged = { alias ->
                            voiceRoomManager.setCustomUserAlias(alias)
                        },
                        onToggleBackgroundScan = { enabled ->
                            voiceRoomManager.setBackgroundScanEnabled(enabled)
                        }
                    )
                }

                AppRoute.CreateRoom -> {
                    CreateRoomScreen(
                        userAlias = uiState.userAlias,
                        onHostRoom = { roomName, pin, maxMembers ->
                            voiceRoomManager.hostRoom(roomName, pin, maxMembers)
                        },
                        onBack = {
                            currentRoute = AppRoute.RoomList
                        }
                    )
                }

                is AppRoute.InRoom -> {
                    InRoomScreen(
                        uiState = uiState,
                        onPttPressChange = { pressed ->
                            voiceRoomManager.setPttPressed(pressed)
                        },
                        onTogglePtt = {
                            voiceRoomManager.togglePtt()
                        },
                        onToggleMute = {
                            voiceRoomManager.toggleMute()
                        },
                        onToggleOpenMic = {
                            voiceRoomManager.toggleOpenMic()
                        },
                        onToggleDeafen = {
                            voiceRoomManager.toggleDeafen()
                        },
                        onLeaveRoom = {
                            voiceRoomManager.leaveRoom()
                            currentRoute = AppRoute.RoomList
                        }
                    )
                }
            }

            // PIN Prompt Dialog Overlay
            val pinPrompt = uiState.pinPrompt
            if (pinPrompt != null) {
                PinDialog(
                    prompt = pinPrompt,
                    onSubmitPin = { pin -> voiceRoomManager.submitPin(pin) },
                    onDismiss = { voiceRoomManager.cancelPinPrompt() }
                )
            }

            // Error Overlay Banner
            val errorMessage = uiState.errorMessage
            if (errorMessage != null) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                        .align(Alignment.BottomCenter),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    )
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .padding(end = 60.dp)
                        )
                        TextButton(
                            onClick = { voiceRoomManager.resetError() },
                            modifier = Modifier.align(Alignment.CenterEnd)
                        ) {
                            Text("DISMISS", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}
