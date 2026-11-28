package com.swiftconnect

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.swiftconnect.bluetooth.AudioDeviceInfo
import com.swiftconnect.comm.HandoffStage
import com.swiftconnect.comm.HandoffState
import com.swiftconnect.comm.PairingUiState
import com.swiftconnect.comm.PendingPairing
import com.swiftconnect.ui.theme.SwiftConnectTheme
import kotlinx.coroutines.delay

private val Ink = Color(0xFF0A0F24)
private val Primary = Color(0xFF3D82F6)
private val Deep = Color(0xFF1A5FD6)
private val MidTint = Color(0xFF9DBCFF)
private val LightTint = Color(0xFFCFDDFF)
private val Muted = Color(0xFF3B4A78)
private val DeleteRed = Color(0xFFDC2F26)

class MainActivity : ComponentActivity() {
    private val viewModel: HomeViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.onPermissionResult()
        startListeningService()
    }

    /** Starts the background service once Bluetooth permissions are granted. */
    private fun startListeningService() {
        if (AppContainer.get(this).ble.hasPermissions()) {
            startForegroundService(Intent(this, SwiftConnectService::class.java))
        }
    }

    override fun onStart() {
        super.onStart()
        AppVisibility.inForeground = true
    }

    override fun onStop() {
        AppVisibility.inForeground = false
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        permissionLauncher.launch(
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.POST_NOTIFICATIONS
            )
        )
        setContent {
            SwiftConnectTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    HomeScreen(viewModel)
                }
            }
        }
    }
}

@Composable
fun HomeScreen(vm: HomeViewModel) {
    val devices by vm.devices.collectAsState()
    val selected by vm.selected.collectAsState()
    val incoming by vm.incomingPairing.collectAsState()
    val handoff by vm.handoff.collectAsState()
    val syncing by vm.syncing.collectAsState()

    val context = LocalContext.current
    LaunchedEffect(Unit) {
        vm.messages.collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }

    HomeContent(
        devices = devices,
        selected = selected,
        onSelect = vm::select,
        onDismiss = vm::dismissDetails,
        onDelete = vm::delete,
        onAddMobile = vm::onAddMobile,
        onAddPeripheral = vm::onAddPeripheral,
        onSwitchHere = vm::onSwitchHere,
        syncing = syncing
    )

    vm.pickerOptions?.let { options ->
        PeripheralPickerDialog(options, onPick = vm::onPickPeripheral, onDismiss = vm::dismissPicker)
    }

    // Phone A: add-phone dialog.
    val pairing = vm.pairingState
    if (pairing != PairingUiState.Idle) {
        PairingDialog(pairing, onSubmit = vm::onCodeEntered, onCancel = vm::dismissPairing)
    }

    // Phone B: someone wants to add this phone.
    incoming?.let { IncomingPairingDialog(it, onDecline = vm::declineIncomingPairing) }

    if (handoff.stage != HandoffStage.IDLE) {
        HandoffDialog(
            state = handoff,
            onClose = vm::dismissHandoff,
            onOpenSettings = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        )
    }
}

@Composable
fun NeoCard(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Box(Modifier.padding(end = 4.dp, bottom = 4.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .hardShadow(20.dp)
                .clip(shape)
                .background(Color.White)
                .border(2.dp, Ink, shape)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content
        )
    }
}

/** Shrinking bar + seconds left, counting down to [deadlineMs]. */
@Composable
fun CountdownBar(deadlineMs: Long, totalMs: Long = 10_000L) {
    var remaining by remember(deadlineMs) { mutableLongStateOf(deadlineMs - System.currentTimeMillis()) }
    LaunchedEffect(deadlineMs) {
        while (remaining > 0) {
            delay(100)
            remaining = deadlineMs - System.currentTimeMillis()
        }
    }
    val shape = RoundedCornerShape(6.dp)
    val fraction = remaining.coerceIn(0L, totalMs).toFloat() / totalMs
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "${(remaining.coerceAtLeast(0L) + 999) / 1000}s left",
            fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Muted
        )
        Box(
            Modifier.fillMaxWidth().height(12.dp).clip(shape)
                .background(LightTint).border(2.dp, Ink, shape)
        ) {
            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(Primary))
        }
    }
}

@Composable
fun PairingDialog(state: PairingUiState, onSubmit: (String) -> Unit, onCancel: () -> Unit) {
    Dialog(onDismissRequest = onCancel) {
        NeoCard {
            when (state) {
                PairingUiState.Searching -> {
                    Text("Add phone", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text("Looking for a nearby phone running SwiftConnect...", fontSize = 13.sp, color = Muted)
                    NeoButton("Cancel", Color.White, Ink, onCancel, icon = Icons.Default.Close,
                        modifier = Modifier.fillMaxWidth().height(48.dp))
                }
                is PairingUiState.EnterCode -> EnterCodeContent(state, onSubmit, onCancel)
                is PairingUiState.Confirming -> {
                    Text("Pairing...", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text("Finishing up with ${state.peerName}.", fontSize = 13.sp, color = Muted)
                }
                is PairingUiState.Failed -> {
                    Text("Couldn't add phone", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text(state.message, fontSize = 13.sp, color = Muted)
                    NeoButton("Close", Color.White, Ink, onCancel, icon = Icons.Default.Close,
                        modifier = Modifier.fillMaxWidth().height(48.dp))
                }
                PairingUiState.Idle -> Unit
            }
        }
    }
}

@Composable
private fun EnterCodeContent(
    state: PairingUiState.EnterCode,
    onSubmit: (String) -> Unit,
    onCancel: () -> Unit
) {
    var code by remember { mutableStateOf("") }
    val fieldShape = RoundedCornerShape(12.dp)

    Text("Enter the code", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)
    Text(
        "${state.peerName} is showing a 6-digit code. Type it here.",
        fontSize = 13.sp, color = Muted
    )
    CountdownBar(state.deadlineMs)
    BasicTextField(
        value = code,
        onValueChange = { code = it.filter(Char::isDigit).take(6) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        textStyle = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Ink, letterSpacing = 6.sp),
        modifier = Modifier.fillMaxWidth().clip(fieldShape).background(LightTint)
            .border(2.dp, Ink, fieldShape).padding(14.dp)
    )
    state.error?.let { Text(it, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = DeleteRed) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        NeoButton("Cancel", Color.White, Ink, onCancel, icon = Icons.Default.Close,
            modifier = Modifier.weight(1f).height(48.dp))
        NeoButton("Add", Primary, Ink, { if (code.length == 6) onSubmit(code) },
            modifier = Modifier.weight(1f).height(48.dp))
    }
}

@Composable
fun IncomingPairingDialog(pending: PendingPairing, onDecline: () -> Unit) {
    val boxShape = RoundedCornerShape(12.dp)
    Dialog(onDismissRequest = {}) {
        NeoCard {
            Text(
                "${pending.peerName} wants to add this phone",
                fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink
            )
            Text("Type this code on ${pending.peerName}:", fontSize = 13.sp, color = Muted)
            Box(
                Modifier.fillMaxWidth().clip(boxShape).background(LightTint)
                    .border(2.dp, Ink, boxShape).padding(14.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    pending.code.chunked(3).joinToString(" "),
                    fontSize = 36.sp, fontWeight = FontWeight.Bold, color = Ink, letterSpacing = 4.sp
                )
            }
            CountdownBar(pending.expiresAtMs)
            NeoButton("Decline", Color.White, Ink, onDecline, icon = Icons.Default.Close,
                modifier = Modifier.fillMaxWidth().height(48.dp))
        }
    }
}

@Composable
fun PeripheralPickerDialog(
    options: List<AudioDeviceInfo>,
    onPick: (AudioDeviceInfo) -> Unit,
    onDismiss: () -> Unit
) {
    val cardShape = RoundedCornerShape(20.dp)
    Dialog(onDismissRequest = onDismiss) {
        Box(Modifier.padding(end = 4.dp, bottom = 4.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .hardShadow(20.dp)
                    .clip(cardShape)
                    .background(Color.White)
                    .border(2.dp, Ink, cardShape)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Add earbuds", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)

                if (options.isEmpty()) {
                    Text(
                        "No paired audio devices found. Pair your earbuds in Bluetooth settings first.",
                        fontSize = 13.sp, color = Muted
                    )
                } else {
                    Column(
                        modifier = Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        options.forEach { info ->
                            val itemShape = RoundedCornerShape(12.dp)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(itemShape)
                                    .background(LightTint)
                                    .border(2.dp, Ink, itemShape)
                                    .clickable { onPick(info) }
                                    .padding(12.dp)
                            ) {
                                Text(info.name, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Ink)
                                Text(info.address, fontSize = 13.sp, color = Muted)
                            }
                        }
                    }
                }

                NeoButton(
                    "Close", Color.White, Ink, onDismiss, icon = Icons.Default.Close,
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                )
            }
        }
    }
}

@Composable
fun HomeContent(
    devices: List<Device>,
    selected: Device?,
    onSelect: (Device) -> Unit,
    onDismiss: () -> Unit,
    onDelete: (Device) -> Unit,
    onAddMobile: () -> Unit,
    onAddPeripheral: () -> Unit,
    onSwitchHere: (Device) -> Unit,
    syncing: Boolean = false
) {
    val mobiles = devices.filter { it.type == DeviceType.MOBILE }
    val peripherals = devices.filter { it.type == DeviceType.PERIPHERAL }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFFDCE7FF))) {
        Box(
            Modifier.size(220.dp).align(Alignment.TopEnd).offset(x = 40.dp, y = 89.dp)
                .background(MidTint, CircleShape)
        )
        Box(
            Modifier.size(220.dp).align(Alignment.BottomStart).offset(x = (-50).dp, y = 35.dp)
                .background(MidTint, CircleShape)
        )

        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding().padding(20.dp),
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            AppTopLogo(syncing = syncing)
            HeaderTagLine()

            SubHeaderWithButton(deviceCount = mobiles.size, mainText = "Mobile Devices", onAddClick = onAddMobile)
            EntryContainer(mobiles, key = { it.id }) { device ->
                MobileDeviceRow(device, onClick = { onSelect(device) })
            }

            SubHeaderWithButton(deviceCount = peripherals.size, mainText = "Bluetooth Peripherals", onAddClick = onAddPeripheral)
            EntryContainer(peripherals, key = { it.id }) { device ->
                PeripheralRow(
                    device,
                    onClick = { onSelect(device) },
                    onSwitchHere = { onSwitchHere(device) }
                )
            }
        }

        selected?.let { device ->
            DeviceDetailsDialog(
                device = device,
                onClose = onDismiss,
                onDelete = { onDelete(device) }
            )
        }
    }
}

@Composable
fun AppTopLogo(modifier: Modifier = Modifier, syncing: Boolean = false) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = painterResource(id = R.drawable.logo_icon_no_spaces),
            contentDescription = "App Logo",
            modifier = Modifier.height(40.dp)
        )

        Text(
            text = "SwiftConnect",
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold
        )

        if (syncing) {
            Spacer(Modifier.weight(1f))
            Text("Syncing...", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Muted)
        }
    }
}
@Composable
fun HeaderTagLine(modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            text = "Stay Fast,",
            fontSize = 35.sp,
            fontWeight = FontWeight.Bold
        )

        Text(
            text = "Stay Connected.",
            fontSize = 35.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun SubHeaderWithButton(
    modifier: Modifier = Modifier,
    deviceCount: Int = 4,
    mainText: String,
    onAddClick: () -> Unit = {}

) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.Start
        ) {
            Text(
                text = mainText,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold
            )

            Text(
                text = "$deviceCount Devices",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }

        AddButton(onClick = onAddClick)
    }
}

@Composable
fun AddButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    shape: Shape = RoundedCornerShape(10.dp)
) {
    // Extra padding on bottom/end ensures the 3.dp offset shadow is never clipped
    Box(
        modifier = modifier.padding(end = 3.dp, bottom = 3.dp)
    ) {
        // 1. Hard Drop Shadow (100% Black, x = 3, y = 3, blur = 0)
        Box(
            modifier = Modifier
                .size(size)
                .offset(x = 3.dp, y = 3.dp)
                .background(color = Color.Black, shape = shape)
        )

        // 2. Main Square Button (#3D82F6 fill + 2.dp black stroke)
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(color = Color(0xFF3D82F6))
                .border(BorderStroke(2.dp, Color.Black), shape = shape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = "Add Device",
                tint = Color.Black,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

// Two rows of 65dp + 16dp spacing, plus half of the third = about 2.5 items visible.
@Composable
fun <T> EntryContainer(
    items: List<T>,
    key: (T) -> Any,
    modifier: Modifier = Modifier,
    row: @Composable (T) -> Unit
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth().height(195.dp).clipToBounds(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = PaddingValues(end = 4.dp, bottom = 4.dp)
    ) {
        items(items, key = key) { row(it) }
    }
}

fun Modifier.hardShadow(radius: Dp, offset: Dp = 4.dp) = drawBehind {
    drawRoundRect(
        color = Color.Black,
        topLeft = Offset(offset.toPx(), offset.toPx()),
        size = size,
        cornerRadius = CornerRadius(radius.toPx())
    )
}

@Composable
fun RowRectangle(
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
    content: @Composable RowScope.() -> Unit
) {
    val radius = 15.dp
    val shape = RoundedCornerShape(radius)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(65.dp)
            .hardShadow(radius)
            .clip(shape)
            .background(Color.White)
            .border(2.dp, Color.Black, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

@Composable
fun IconTile(icon: ImageVector, status: DeviceStatus) {
    val (fill, tint) = when (status) {
        is DeviceStatus.ConnectedTo -> Primary to Ink
        DeviceStatus.Nearby -> MidTint to Ink
        DeviceStatus.Offline -> Deep to Color.White
    }
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier.size(44.dp).clip(shape).background(fill).border(2.dp, Ink, shape),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(26.dp))
    }
}

@Composable
fun DeviceTexts(device: Device, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        Text(
            device.name, fontSize = 17.sp, fontWeight = FontWeight.Bold,
            color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis
        )
        Text(
            device.status.label(), fontSize = 13.sp, fontWeight = FontWeight.Normal,
            color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun MobileDeviceRow(device: Device, onClick: () -> Unit) {
    RowRectangle(onClick = onClick) {
        IconTile(Icons.Default.PhoneAndroid, device.status)
        Spacer12()
        DeviceTexts(device, Modifier.weight(1f))
    }
}

@Composable
fun PeripheralRow(device: Device, onClick: () -> Unit, onSwitchHere: () -> Unit) {
    RowRectangle(onClick = onClick) {
        IconTile(Icons.Default.Headphones, device.status)
        Spacer12()
        DeviceTexts(device, Modifier.weight(1f))
        val heldHere = (device.status as? DeviceStatus.ConnectedTo)?.isThisPhone == true
        if (!heldHere && device.status != DeviceStatus.Offline) {
            Spacer12()
            NeoButton(
                text = "Switch Here", container = Primary, content = Ink,
                onClick = onSwitchHere, fontSize = 12.sp, radius = 8.dp,
                shadow = 2.dp, modifier = Modifier.height(34.dp)
            )
        }
    }
}

@Composable
private fun RowScope.Spacer12() = Box(Modifier.width(12.dp))

@Composable
fun NeoButton(
    text: String,
    container: Color,
    content: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    fontSize: androidx.compose.ui.unit.TextUnit = 14.sp,
    radius: Dp = 12.dp,
    shadow: Dp = 3.dp
) {
    val shape = RoundedCornerShape(radius)
    Row(
        modifier = modifier
            .padding(end = shadow, bottom = shadow)
            .hardShadow(radius, shadow)
            .clip(shape)
            .background(container)
            .border(2.dp, Ink, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) Icon(icon, null, tint = content, modifier = Modifier.size(20.dp))
        Text(text, fontSize = fontSize, fontWeight = FontWeight.Bold, color = content)
    }
}
@Composable
fun DashedDivider() {
    Box(
        Modifier.fillMaxWidth().height(1.dp).drawBehind {
            drawLine(
                color = MidTint,
                start = Offset(0f, 0f),
                end = Offset(size.width, 0f),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
            )
        }
    )
}

@Composable
private fun DetailField(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Muted)
        Text(value, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Ink)
    }
}

@Composable
fun DeviceDetailsDialog(device: Device, onClose: () -> Unit, onDelete: () -> Unit) {
    val cardShape = RoundedCornerShape(20.dp)
    Dialog(onDismissRequest = onClose) {
        Box(Modifier.padding(end = 4.dp, bottom = 4.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .hardShadow(20.dp)
                    .clip(cardShape)
                    .background(Color.White)
                    .border(2.dp, Ink, cardShape)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Header: tile + name + type
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    IconTile(
                        if (device.type == DeviceType.MOBILE) Icons.Default.PhoneAndroid else Icons.Default.Headphones,
                        device.status
                    )
                    Column {
                        Text(device.name, fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Ink)
                        Text(
                            if (device.type == DeviceType.MOBILE) "Mobile Device" else "Bluetooth Peripheral",
                            fontSize = 13.sp, color = Muted
                        )
                    }
                }

                // Info panel
                val panel = RoundedCornerShape(16.dp)
                Column(
                    modifier = Modifier.fillMaxWidth().clip(panel).background(LightTint)
                        .border(2.dp, Ink, panel).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    DetailField("Name", device.name)
                    DashedDivider()
                    DetailField("Status", device.status.label())
                    DashedDivider()
                    if (device.type == DeviceType.MOBILE) {
                        DetailField("Device ID", device.id.take(8).uppercase())
                    } else {
                        DetailField("Bluetooth Address", device.address)
                    }
                }

                // Buttons
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    NeoButton(
                        "Close", Color.White, Ink, onClose, icon = Icons.Default.Close,
                        modifier = Modifier.weight(1f).height(48.dp)
                    )
                    NeoButton(
                        "Delete", DeleteRed, Color.White, onDelete, icon = Icons.Default.Delete,
                        modifier = Modifier.weight(1f).height(48.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun HandoffDialog(state: HandoffState, onClose: () -> Unit, onOpenSettings: () -> Unit) {
    // Success closes itself after a moment.
    LaunchedEffect(state.stage) {
        if (state.stage == HandoffStage.DONE) {
            delay(2_500)
            onClose()
        }
    }
    Dialog(onDismissRequest = onClose) {
        NeoCard {
            when (state.stage) {
                HandoffStage.DONE -> {
                    Text("Connected", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text("${state.accessoryName} is now on this phone.", fontSize = 13.sp, color = Muted)
                    state.message?.let { Text(it, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Muted) }
                }
                HandoffStage.FAILED -> {
                    Text("Handoff failed", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text(state.message ?: "Something went wrong.", fontSize = 13.sp, color = Muted)
                    NeoButton("Open Bluetooth settings", Primary, Ink, onOpenSettings,
                        modifier = Modifier.fillMaxWidth().height(48.dp))
                    NeoButton("Close", Color.White, Ink, onClose, icon = Icons.Default.Close,
                        modifier = Modifier.fillMaxWidth().height(48.dp))
                }
                else -> {
                    Text("Switching ${state.accessoryName}", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text("Step ${state.stage.step} of 5", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Muted)
                    Text(handoffStageText(state), fontSize = 13.sp, color = Muted)
                    NeoButton("Cancel", Color.White, Ink, onClose, icon = Icons.Default.Close,
                        modifier = Modifier.fillMaxWidth().height(48.dp))
                }
            }
        }
    }
}

private fun handoffStageText(state: HandoffState): String {
    val peer = state.peerName ?: "the other phone"
    return when (state.stage) {
        HandoffStage.SEARCHING -> "Looking for your other device..."
        HandoffStage.QUERYING -> "Checking whether $peer has the earbuds..."
        HandoffStage.REQUESTING -> "Asking $peer to let go..."
        HandoffStage.WAITING_FOR_CONFIRMATION -> "Waiting for $peer to confirm..."
        HandoffStage.CONNECTING -> "Connecting the earbuds to this phone..."
        else -> ""
    }
}

// Allows you to view the UI inside Android Studio without running the app
@Preview(showBackground = true)
@Composable
fun HomeScreenPreview() {
    SwiftConnectTheme {
        HomeContent(
            devices = listOf(
                Device("1", "A4:C1:38:5F:02:9E", "My Other Phone", DeviceType.MOBILE, DeviceStatus.ConnectedTo("Earphone")),
                Device("2", "A4:C1:38:5F:02:9F", "Infinix Note 40 5G", DeviceType.MOBILE, DeviceStatus.Nearby),
                Device("3", "11:22:33:44:55:01", "Earphone", DeviceType.PERIPHERAL, DeviceStatus.ConnectedTo("My Other Phone")),
            ),
            selected = null,
            onSelect = {}, onDismiss = {}, onDelete = {},
            onAddMobile = {}, onAddPeripheral = {}, onSwitchHere = {}
        )
    }
}