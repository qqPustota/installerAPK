package com.qqpustota.apkinstaller

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import java.util.Locale

data class PackageFile(val name: String, val uri: Uri, val size: Long, val extension: String)

class MainActivity : ComponentActivity() {
    private var selectedTree by mutableStateOf<Uri?>(null)
    private var packageFiles by mutableStateOf<List<PackageFile>>(emptyList())
    private var message by mutableStateOf("Выберите папку, чтобы найти установочные файлы")
    private val treePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            selectedTree = uri
            scan(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = dynamicColorScheme()) {
                InstallerScreen(
                    files = packageFiles,
                    status = message,
                    onChooseFolder = { treePicker.launch(null) },
                    onRefresh = { selectedTree?.let(::scan) },
                    onInstall = ::install
                )
            }
        }
    }

    private fun dynamicColorScheme(): ColorScheme =
        if (android.os.Build.VERSION.SDK_INT >= 31) dynamicLightColorScheme(this)
        else lightColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF6750A4))

    private fun scan(tree: Uri) {
        message = "Поиск пакетов…"
        val found = mutableListOf<PackageFile>()
        fun walk(dir: DocumentFile, depth: Int) {
            if (depth > 12) return
            dir.listFiles().forEach { file ->
                if (file.isDirectory) walk(file, depth + 1)
                else {
                    val ext = file.name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT) ?: ""
                    if (ext in setOf("apk", "xapk", "apkm", "apks", "apkx", "apk+")) {
                        found += PackageFile(file.name ?: "Без имени", file.uri, file.length(), ext)
                    }
                }
            }
        }
        runCatching { DocumentFile.fromTreeUri(this, tree)?.let { walk(it, 0) } }
            .onFailure { message = "Не удалось просканировать папку: ${it.localizedMessage}" }
        packageFiles = found.sortedBy { it.name.lowercase(Locale.ROOT) }
        if (found.isEmpty()) message = "Поддерживаемые файлы не найдены"
        else message = "Найдено пакетов: ${found.size}"
    }

    private fun install(file: PackageFile) {
        if (file.extension != "apk") {
            message = "Архивный пакет обнаружен. Поддержка распаковки и установки split-компонентов ещё не подключена."
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(file.uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
            .onFailure { message = "Не удалось открыть установщик Android: ${it.localizedMessage}" }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InstallerScreen(
    files: List<PackageFile>,
    status: String,
    onChooseFolder: () -> Unit,
    onRefresh: () -> Unit,
    onInstall: (PackageFile) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = files.filter { it.name.contains(query, ignoreCase = true) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("APK Installer") },
                actions = { IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, "Обновить список") } }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp)) {
            Spacer(Modifier.height(12.dp))
            Text("Установочные пакеты", style = MaterialTheme.typography.headlineSmall)
            Text("Найди APK и пакетные архивы в выбранной папке", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            FilledTonalButton(onClick = onChooseFolder, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.FolderOpen, null)
                Spacer(Modifier.width(8.dp))
                Text("Выбрать папку для сканирования")
            }
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                leadingIcon = { Icon(Icons.Default.Search, null) },
                placeholder = { Text("Поиск файлов") },
                singleLine = true
            )
            Spacer(Modifier.height(12.dp))
            Text(status, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
            Spacer(Modifier.height(8.dp))
            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.Android, null, modifier = Modifier.size(52.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.height(8.dp))
                        Text("Здесь появятся найденные пакеты")
                    }
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
                    items(filtered, key = { it.uri.toString() }) { file ->
                        Card(Modifier.fillMaxWidth().clickable { onInstall(file) }) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.InstallMobile, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(file.name, style = MaterialTheme.typography.titleSmall, maxLines = 2)
                                    Text("${file.extension.uppercase(Locale.ROOT)} • ${formatSize(file.size)}", style = MaterialTheme.typography.bodySmall)
                                }
                                TextButton(onClick = { onInstall(file) }) { Text("Открыть") }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes Б"
    bytes < 1024 * 1024 -> "${bytes / 1024} КБ"
    else -> String.format(Locale.getDefault(), "%.1f МБ", bytes / (1024.0 * 1024.0))
}
