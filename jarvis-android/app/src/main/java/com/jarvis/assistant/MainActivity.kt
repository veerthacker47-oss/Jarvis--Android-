package com.jarvis.assistant

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.jarvis.assistant.automation.ScreenCaptureConsentManager
import com.jarvis.assistant.ui.JarvisRootScreen
import com.jarvis.assistant.ui.state.JarvisMainViewModel
import com.jarvis.assistant.ui.theme.JarvisColors
import com.jarvis.assistant.ui.theme.JarvisTheme
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(JarvisColors.Obsidian.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(JarvisColors.Obsidian.toArgb())
        )
        setContent {
            JarvisTheme {
                val vm: JarvisMainViewModel = viewModel()
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                val lifecycleOwner = LocalLifecycleOwner.current
                var pendingCameraFile by remember { mutableStateOf<File?>(null) }

                val micPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) {
                    vm.refreshPermissions()
                }

                val cameraPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) {
                    vm.refreshPermissions()
                }

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) {
                    vm.refreshPermissions()
                }

                val screenCaptureLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    vm.onMediaProjectionConsentResult(result.resultCode, result.data)
                }

                val pickImagesLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickMultipleVisualMedia(maxItems = 4)
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        vm.addImageAttachments(uris)
                    }
                }

                val pickVideoLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.PickVisualMedia()
                ) { uri ->
                    if (uri != null) {
                        vm.addVideoAttachment(uri)
                    }
                }

                val takePhotoLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.TakePicture()
                ) { captured ->
                    val file = pendingCameraFile
                    pendingCameraFile = null
                    if (captured && file != null && file.exists()) {
                        vm.onCameraPhotoCaptured(file)
                    }
                }

                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            vm.refreshPermissions()
                            vm.onAppForegrounded()
                        } else if (event == Lifecycle.Event.ON_PAUSE) {
                            vm.onAppBackgrounded()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                LaunchedEffect(Unit) {
                    vm.refreshPermissions()
                }

                JarvisRootScreen(
                    uiState = uiState,
                    viewModel = vm,
                    onRequestMicrophonePermission = {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onRequestCameraPermission = {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    },
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onRequestScreenCaptureConsent = {
                        screenCaptureLauncher.launch(ScreenCaptureConsentManager.createCaptureIntent(this))
                    },
                    onPickImages = {
                        pickImagesLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    onPickVideo = {
                        pickVideoLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    },
                    onCaptureCameraPhoto = {
                        val file = vm.createCameraCaptureFile()
                        pendingCameraFile = file
                        val uri = FileProvider.getUriForFile(
                            this,
                            "${this.packageName}.fileprovider",
                            file
                        )
                        takePhotoLauncher.launch(uri)
                    }
                )
            }
        }
    }
}
