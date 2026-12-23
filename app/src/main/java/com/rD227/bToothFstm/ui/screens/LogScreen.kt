package com.rD227.bToothFstm.ui.screens

import android.content.res.Configuration
import android.widget.Toast
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.Writer
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import com.rD227.bToothFstm.data.AppSettingsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.rD227.bToothFstm.R
import com.rD227.bToothFstm.data.ConnectionType
import com.rD227.bToothFstm.data.LogDirection
import com.rD227.bToothFstm.data.LogEntry
import com.rD227.bToothFstm.data.LogFilter
import com.rD227.bToothFstm.ui.theme.AppTheme
import com.rD227.bToothFstm.data.LogData
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class LogCRLFDisplay { CLEAN, ESCAPED }

fun formatLogText(text: String, display: LogCRLFDisplay): String {
    return when (display) {
        LogCRLFDisplay.CLEAN -> text.trimEnd('\r', '\n')
        LogCRLFDisplay.ESCAPED -> buildString {
            text.forEach { character ->
                when {
                    character == '\\' -> append("\\\\")
                    character == '\r' -> append("\\r")
                    character == '\n' -> append("\\n")
                    character == '\t' -> append("\\t")
                    character == '\b' -> append("\\b")
                    character == '\u000C' -> append("\\f")
                    character.isISOControl() -> append("\\u%04X".format(character.code))
                    else -> append(character)
                }
            }
        }
    }
}

fun formatLogEntry(entry: LogEntry, display: LogCRLFDisplay, hexMode: Boolean = false): String {
    return if (hexMode && entry.hex != null) entry.hex else formatLogText(entry.text, display)
}

private val LogDirection.label: String
    get() = when (this) {
        LogDirection.REQUEST -> "请求发送"
        LogDirection.SENT -> "本地写入成功"
        LogDirection.RECEIVED -> "来自设备"
        LogDirection.EVENT -> "本地诊断"
    }

internal fun writeLogText(writer: Writer, entries: List<LogEntry>, display: LogCRLFDisplay, hexMode: Boolean) {
    val dates = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    for (entry in entries) {
        val transport = if (entry.type == ConnectionType.BLE) "BLE" else "SPP"
        writer.appendLine("[${dates.format(Date(entry.timestamp))}] [${entry.direction.label}] $transport ${entry.address}")
        writer.appendLine(formatLogEntry(entry, display, hexMode))
    }
}

@Composable
private fun ExportLogsButton(entries: List<LogEntry>, display: LogCRLFDisplay, hexMode: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<List<LogEntry>>(emptyList()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val snapshot = pending
        pending = emptyList()
        if (uri == null) return@rememberLauncherForActivityResult
        if (snapshot.isEmpty()) {
            Toast.makeText(context, "日志已失效，请重新导出", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val message = try {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("无法打开目标文件")
                    stream.bufferedWriter(Charsets.UTF_8).use { writeLogText(it, snapshot, display, hexMode) }
                }
                "已导出 ${snapshot.size} 条日志"
            } catch (error: IOException) {
                "导出失败：${error.localizedMessage}"
            } catch (error: SecurityException) {
                "无法写入所选位置"
            }
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }
    IconButton(enabled = entries.isNotEmpty(), onClick = {
        pending = entries.toList()
        val date = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        launcher.launch("WireFstm-$date.txt")
    }) {
        Icon(Icons.Default.FileDownload, contentDescription = "导出当前日志为 TXT")
    }
}

@Composable
fun LogScreen(
    modifier: Modifier = Modifier,
    settings: AppSettingsState = AppSettingsState(),
    onOpenSettings: () -> Unit = {},
    isSettingsOpen: Boolean = false
) {
    var filter by rememberSaveable { mutableStateOf(LogFilter.ALL) }
    val textDisplay = if (settings.showCrlf) LogCRLFDisplay.ESCAPED else LogCRLFDisplay.CLEAN
    LogScreenContent(
        modifier = modifier,
        filter = filter,
        onFilterChange = { filter = it },
        textDisplay = textDisplay,
        onClear = LogData::clearLogs,
        settings = settings,
        onOpenSettings = onOpenSettings,
        isSettingsOpen = isSettingsOpen
    )
}

@Composable
fun RoundIconButton(iconRes: Int, rotation: Float, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(56.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .clickable {
                onClick()
            }
            .padding(12.dp),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(id = iconRes),
            contentDescription = null,
            modifier = Modifier
                .size(28.dp)
                .rotate(rotation),
            colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.primary)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogScreenContent(
    filter: LogFilter,
    onFilterChange: (LogFilter) -> Unit,
    textDisplay: LogCRLFDisplay,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    settings: AppSettingsState = AppSettingsState(),
    onOpenSettings: () -> Unit = {},
    isSettingsOpen: Boolean = false
) {
    val displayedLogs = LogData.displayedLogs(filter)
    val context = LocalContext.current
    var selected by remember(filter) { mutableStateOf(emptySet<Long>()) }
    val chosen = displayedLogs.filter { it.id in selected }
    val selecting = chosen.isNotEmpty()
    BackHandler(selecting) { selected = emptySet() }
    fun copy(entries: List<LogEntry>) {
        val text = entries.joinToString("\n") { formatLogEntry(it, textDisplay, settings.hexMode) }
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("WireFstm", text))
        if (android.os.Build.VERSION.SDK_INT < 33) {
            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
        }
    }
    val timestampFormatter = remember {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    }
    val listState = rememberLazyListState()

    LaunchedEffect(displayedLogs.lastOrNull()?.id, settings.autoScrollLogs, selecting) {
        if (!selecting && settings.autoScrollLogs && displayedLogs.isNotEmpty()) {
            listState.animateScrollToItem(displayedLogs.size - 1)
        }
    }

    val gearRotation by animateFloatAsState(
        targetValue = if (isSettingsOpen) 180f else 0f,
        label = "gear-rotation"
    )

    Box(modifier = Modifier.fillMaxSize(1f)) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = if (selecting) "已选 ${chosen.size} 条" else stringResource(R.string.log_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                    },
                    actions = {
                        if (selecting) {
                            IconButton(onClick = { selected = emptySet() }) {
                                Icon(Icons.Default.Close, "取消选择")
                            }
                            IconButton(onClick = { copy(chosen) }) {
                                Icon(Icons.Default.ContentCopy, "复制所选消息")
                            }
                        }
                        ExportLogsButton(if (selecting) chosen else displayedLogs, textDisplay, settings.hexMode)
                        if (!selecting) IconButton(onClick = onClear, enabled = LogData.logs.isNotEmpty()) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = stringResource(R.string.log_clear),
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                        RoundIconButton(
                            iconRes = R.drawable.gear,
                            rotation = gearRotation,
                            onClick = onOpenSettings
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )
            },
            modifier = modifier
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                LogFilterRow(
                    filter = filter,
                    onFilterChange = onFilterChange
                )
                if (displayedLogs.isEmpty()) {
                    EmptyLogPlaceholder(Modifier.weight(1f))
                } else {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(displayedLogs, key = { it.id }) { entry ->
                            val picked = entry.id in selected
                            LogEntryRow(
                                modifier = Modifier
                                    .background(if (picked) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                        RoundedCornerShape(12.dp))
                                    .combinedClickable(
                                        onLongClickLabel = "复制此条消息",
                                        onLongClick = { copy(listOf(entry)) },
                                        onClickLabel = if (picked) "取消选中" else "选中消息",
                                        onClick = { selected = if (picked) selected - entry.id else selected + entry.id }
                                    ).padding(vertical = 4.dp),
                                entry = entry,
                                formattedTimestamp = timestampFormatter.format(Date(entry.timestamp)),
                                textDisplay = textDisplay,
                                showTimestamps = settings.showTimestamps,
                                hexMode = settings.hexMode
                            )
                        }
                    }
                }
            }
        }
    }
}

/****/
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogFilterRow(
    filter: LogFilter,
    onFilterChange: (LogFilter) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        LogFilter.entries.forEach { candidate ->
            val label = when (candidate) {
                LogFilter.ALL -> stringResource(R.string.log_filter_all)
                LogFilter.SENT -> stringResource(R.string.log_sent)
                LogFilter.RECEIVED -> stringResource(R.string.log_received)
            }
            FilterChip(
                selected = filter == candidate,
                onClick = { onFilterChange(candidate) },
                label = { Text(label) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
        Spacer(modifier = Modifier.weight(1f))
    }
}

@Composable
fun LogEntryRow(
    entry: LogEntry,
    formattedTimestamp: String,
    textDisplay: LogCRLFDisplay,
    showTimestamps: Boolean = true,
    hexMode: Boolean = false,
    modifier: Modifier = Modifier
) {
    val isSent = entry.direction == LogDirection.SENT || entry.direction == LogDirection.REQUEST
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Surface(
            shape = CircleShape,
            color = if (isSent) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.secondaryContainer
            },
            modifier = Modifier.size(34.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = when (entry.direction) {
                        LogDirection.REQUEST, LogDirection.SENT -> Icons.Default.ArrowUpward
                        LogDirection.RECEIVED -> Icons.Default.ArrowDownward
                        LogDirection.EVENT -> Icons.Default.Info
                    },
                    contentDescription = null,
                    tint = if (isSent) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.secondary
                    },
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = buildString {
                        append(entry.direction.label)
                        append(" · ")
                        append(
                            stringResource(
                                if (entry.type == ConnectionType.BLE) {
                                    R.string.transport_ble
                                } else {
                                    R.string.transport_spp
                                }
                            )
                        )
                        append(" · ")
                        append(entry.address)
                    },
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isSent) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.secondary
                    }
                )
                if (showTimestamps) {
                    Text(
                        text = formattedTimestamp,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(
                    topStart = 2.dp,
                    topEnd = 12.dp,
                    bottomStart = 12.dp,
                    bottomEnd = 12.dp
                ),
                color = if (isSent) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier.padding(top = 4.dp)
            ) {
                Text(
                    text = formatLogEntry(entry, textDisplay, hexMode),
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp
                    ),
                    color = if (isSent) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
fun EmptyLogPlaceholder(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Default.History,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(56.dp)
            )
            Text(
                text = stringResource(R.string.log_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp)
            )
        }
    }
}

@Preview(showBackground = true, name = "Log — Light")
@Preview(
    showBackground = true,
    uiMode = Configuration.UI_MODE_NIGHT_YES,
    name = "Log — Dark"
)
@Composable
private fun LogScreenPreview() {
    AppTheme(dynamicColor = false) {
        LogScreenContent(
            filter = LogFilter.ALL,
            onFilterChange = {},
            textDisplay = LogCRLFDisplay.CLEAN,
            onClear = {},
            isSettingsOpen = false
        )
    }
}
