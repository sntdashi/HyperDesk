package id.sntdashi.hyperdesk

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopMac
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private lateinit var client: SidecarClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val prefs = getSharedPreferences("hyperdesk", Context.MODE_PRIVATE)
        val savedHost = prefs.getString("host", "172.17.17.23") ?: "172.17.17.23"
        client = SidecarClient(savedHost)
        client.start()

        setContent {
            SidecarScreen(
                client = client,
                initialHost = savedHost,
                onSaveHost = { h ->
                    prefs.edit().putString("host", h).apply()
                    client.setHost(h)
                },
                onDisconnectExit = {
                    client.stop(sendDisconnect = true)
                    finish()
                },
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        client.stop(sendDisconnect = false)
    }
}

@SuppressLint("ClickableViewAccessibility")
@Composable
private fun SidecarScreen(
    client: SidecarClient,
    initialHost: String,
    onSaveHost: (String) -> Unit,
    onDisconnectExit: () -> Unit,
) {
    val ui by client.state.collectAsState()
    var fillScreen by remember { mutableStateOf(false) }
    var dockExpanded by remember { mutableStateOf(false) }
    var showHostDialog by remember { mutableStateOf(false) }
    var hostInput by remember { mutableStateOf(initialHost) }

    val aspect = if (ui.width > 0 && ui.height > 0) ui.width.toFloat() / ui.height.toFloat() else (16f / 9f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        // Hardware-Decoded 60fps OLED Video Canvas + Full Multitouch Surface
        val surfaceModifier = if (fillScreen) {
            Modifier.fillMaxSize()
        } else {
            Modifier
                .fillMaxHeight()
                .aspectRatio(aspect, matchHeightConstraintsFirst = true)
        }

        AndroidView(
            modifier = surfaceModifier,
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            client.setSurface(holder.surface)
                        }
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            client.setSurface(holder.surface)
                        }
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            client.setSurface(null)
                        }
                    })

                    val handler = Handler(Looper.getMainLooper())
                    var downX = 0f
                    var downY = 0f
                    var lastScrollY = 0f
                    var twoFingerMode = false
                    var rightClickFired = false
                    var downSent = false

                    val longPressRunnable = Runnable {
                        if (!twoFingerMode && downSent) {
                            rightClickFired = true
                            client.sendTouch(SidecarClient.ACT_UP, downX, downY, 0f)
                            client.sendTouch(SidecarClient.ACT_RIGHT_CLICK, downX, downY, 0f)
                        }
                    }

                    setOnTouchListener { v: View, ev: MotionEvent ->
                        val w = v.width.coerceAtLeast(1).toFloat()
                        val h = v.height.coerceAtLeast(1).toFloat()
                        val nx = (ev.x / w).coerceIn(0f, 1f)
                        val ny = (ev.y / h).coerceIn(0f, 1f)

                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downX = nx
                                downY = ny
                                twoFingerMode = false
                                rightClickFired = false
                                downSent = true
                                client.sendTouch(SidecarClient.ACT_DOWN, nx, ny, 0f)
                                handler.removeCallbacks(longPressRunnable)
                                handler.postDelayed(longPressRunnable, 480L)
                            }
                            MotionEvent.ACTION_POINTER_DOWN -> {
                                handler.removeCallbacks(longPressRunnable)
                                if (!twoFingerMode && downSent) {
                                    client.sendTouch(SidecarClient.ACT_UP, downX, downY, 0f)
                                    downSent = false
                                }
                                twoFingerMode = true
                                lastScrollY = (ev.getY(0) + ev.getY(1)) * 0.5f
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (twoFingerMode && ev.pointerCount >= 2) {
                                    val midY = (ev.getY(0) + ev.getY(1)) * 0.5f
                                    val delta = midY - lastScrollY
                                    if (abs(delta) > 22f) {
                                        val steps = if (delta > 0) 1f else -1f
                                        client.sendTouch(SidecarClient.ACT_SCROLL, nx, ny, steps)
                                        lastScrollY = midY
                                    }
                                } else if (!twoFingerMode && !rightClickFired) {
                                    if (abs(nx - downX) > 0.015f || abs(ny - downY) > 0.015f) {
                                        handler.removeCallbacks(longPressRunnable)
                                    }
                                    client.sendTouch(SidecarClient.ACT_MOVE, nx, ny, 0f)
                                }
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                handler.removeCallbacks(longPressRunnable)
                                if (downSent && !rightClickFired) {
                                    client.sendTouch(SidecarClient.ACT_UP, nx, ny, 0f)
                                }
                                downSent = false
                                twoFingerMode = false
                                rightClickFired = false
                            }
                        }
                        true
                    }
                }
            },
        )

        // Sleek Apple Sidecar Connecting Overlay (auto-vanishes when video locks in)
        AnimatedVisibility(
            visible = !ui.connected || ui.fps == 0,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(28.dp))
                    .background(Color(0xD810131C))
                    .border(1.dp, Color(0x30FFFFFF), RoundedCornerShape(28.dp))
                    .padding(horizontal = 32.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = Icons.Rounded.DesktopMac,
                    contentDescription = null,
                    tint = Color(0xFF64D2FF),
                    modifier = Modifier.size(34.dp),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "HyperDesk Sidecar",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (ui.connected) "Waiting for 1080p60 frame stream…" else ui.status,
                    color = Color(0xFFA0A8BC),
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(14.dp))
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    color = Color(0xFF0A84FF),
                    strokeWidth = 2.4.dp,
                )
            }
        }

        // Apple Sidecar Translucent Left-Edge Dock Pill
        Row(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnimatedVisibility(
                visible = dockExpanded,
                enter = slideInHorizontally { -it } + fadeIn(),
                exit = slideOutHorizontally { -it } + fadeOut(),
            ) {
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color(0xD812151E))
                        .border(1.dp, Color(0x30FFFFFF), RoundedCornerShape(22.dp))
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Live Telemetry Dot + FPS
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (ui.connected) Color(0xFF32D74B) else Color(0xFFFF9F0A)),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = if (ui.connected) "${ui.fps}fps · ${ui.pingMs}ms" else "Offline",
                            color = Color(0xFFD6DCE8),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    SidecarDockBtn(
                        icon = Icons.Rounded.OpenInNew,
                        label = "Pull Win",
                        accent = Color(0xFF0A84FF),
                        onClick = {
                            client.sendTouch(SidecarClient.ACT_MOVE_WIN, 0f, 0f, 0f)
                            dockExpanded = false
                        },
                    )
                    SidecarDockBtn(
                        icon = Icons.Rounded.AspectRatio,
                        label = if (fillScreen) "16:9 Fit" else "OLED Fill",
                        accent = Color(0xFF64D2FF),
                        onClick = { fillScreen = !fillScreen },
                    )
                    SidecarDockBtn(
                        icon = Icons.Rounded.Wifi,
                        label = "Host IP",
                        accent = Color(0xFFBF5AF2),
                        onClick = { showHostDialog = true },
                    )
                    SidecarDockBtn(
                        icon = Icons.Rounded.Close,
                        label = "End",
                        accent = Color(0xFFFF453A),
                        onClick = onDisconnectExit,
                    )
                }
            }

            // Minimal translucent pull handle (barely visible when collapsed!)
            Box(
                modifier = Modifier
                    .padding(start = if (dockExpanded) 6.dp else 0.dp)
                    .width(24.dp)
                    .height(64.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (dockExpanded) Color(0xB0181C28) else Color(0x40FFFFFF))
                    .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(12.dp))
                    .clickable { dockExpanded = !dockExpanded },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (dockExpanded) Icons.Rounded.ChevronLeft else Icons.Rounded.ChevronRight,
                    contentDescription = "Sidecar Controls",
                    tint = Color.White,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }

    if (showHostDialog) {
        AlertDialog(
            onDismissRequest = { showHostDialog = false },
            title = { Text("Arch Linux Host IP") },
            text = {
                OutlinedTextField(
                    value = hostInput,
                    onValueChange = { hostInput = it },
                    singleLine = true,
                    label = { Text("LAN IP or 127.0.0.1") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onSaveHost(hostInput.trim())
                    showHostDialog = false
                }) { Text("Connect") }
            },
            dismissButton = {
                TextButton(onClick = { showHostDialog = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SidecarDockBtn(
    icon: ImageVector,
    label: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .width(68.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.20f))
            .border(1.dp, accent.copy(alpha = 0.48f), RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(17.dp))
        Spacer(Modifier.height(2.dp))
        Text(text = label, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
    }
}
