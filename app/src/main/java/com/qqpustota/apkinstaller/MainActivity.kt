package com.qqpustota.apkinstaller

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.Manifest
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.provider.Settings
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipFile

data class PackageFile(val name: String, val uri: Uri, val size: Long, val extension: String, val folderPath: String)

class MainActivity : ComponentActivity() {
    private var selectedTree by mutableStateOf<Uri?>(null)
    private var packageFiles by mutableStateOf<List<PackageFile>>(emptyList())
    private var message by mutableStateOf("Выберите папку, чтобы найти установочные файлы")
    private var installing by mutableStateOf(false)
    private var scanning by mutableStateOf(false)
    private var scanJob: Job? = null
    private var pendingBroadScan = false

    private val treePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            selectedTree = uri
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_TREE, uri.toString()).apply()
            scan(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val savedTree = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_TREE, null)?.let(Uri::parse)
        selectedTree = savedTree
        setContent {
            MaterialTheme(colorScheme = dynamicColorScheme()) {
                InstallerScreen(
                    files = packageFiles,
                    status = message,
                    busy = installing || scanning,
                    onChooseFolder = { treePicker.launch(null) },
                    onScanAll = ::requestBroadStorageAccess,
                    onRefresh = { if (hasBroadStorageAccess()) scanAllStorage() else selectedTree?.let(::scan) },
                    onInstall = ::install
                )
            }
        }
        savedTree?.let(::scan)
    }

    override fun onResume() {
        super.onResume()
        if (pendingBroadScan) {
            pendingBroadScan = false
            if (hasBroadStorageAccess()) scanAllStorage()
            else message = "Доступ ко всей общей памяти не предоставлен. Можно выбрать отдельную папку."
        }
        val completed = getSharedPreferences(InstallStatusReceiver.PREFS, MODE_PRIVATE)
            .getString(InstallStatusReceiver.KEY_RESULT, null)
        if (!completed.isNullOrBlank()) {
            message = completed
            getSharedPreferences(InstallStatusReceiver.PREFS, MODE_PRIVATE).edit()
                .remove(InstallStatusReceiver.KEY_RESULT).apply()
        }
    }

    private fun dynamicColorScheme(): ColorScheme =
        if (android.os.Build.VERSION.SDK_INT >= 31) dynamicLightColorScheme(this)
        else lightColorScheme(primary = androidx.compose.ui.graphics.Color(0xFF6750A4))


    private fun hasBroadStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    private fun requestBroadStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            pendingBroadScan = true
            message = "Нужно разрешить доступ ко всем файлам в настройках Android"
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                })
            }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                    .onFailure { message = "Android не открыл настройки доступа: \${it.localizedMessage}" }
            }
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            storagePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            scanAllStorage()
        }
    }

    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) scanAllStorage()
            else message = "Разрешение на чтение общей памяти не предоставлено"
        }

    private fun scanAllStorage() {
        if (!hasBroadStorageAccess()) {
            message = "Нет разрешения на чтение всей доступной общей памяти"
            return
        }
        scanJob?.cancel()
        scanning = true
        message = "Сканирование доступной общей памяти…"
        scanJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { scanAllFiles() } }
            scanning = false
            result.onSuccess { found ->
                packageFiles = found
                message = if (found.isEmpty()) {
                    "Пакеты не найдены. Папки Android/data и Android/obb пропускаются."
                } else {
                    "Найдено пакетов: ${found.size}. Android/data и Android/obb не сканируются."
                }
            }.onFailure {
                message = "Ошибка сканирования памяти: ${it.localizedMessage ?: "нет доступа"}"
            }
        }
    }

    private fun scanAllFiles(): List<PackageFile> {
        val roots = linkedSetOf<File>()
        roots += Environment.getExternalStorageDirectory()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val storageManager = getSystemService(StorageManager::class.java)
            storageManager.storageVolumes.forEach { volume ->
                runCatching { volume.directory }.getOrNull()?.let { roots += it }
            }
        }
        val found = mutableListOf<PackageFile>()
        val visitedPaths = HashSet<String>()
        var visited = 0

        fun walk(dir: File, depth: Int) {
            if (depth > MAX_SCAN_DEPTH || visited >= MAX_SCANNED_ITEMS) return
            val canonical = runCatching { dir.canonicalPath }.getOrNull() ?: return
            if (!visitedPaths.add(canonical)) return
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return
            for (child in children) {
                if (++visited > MAX_SCANNED_ITEMS) return
                if (child.isDirectory) {
                    val isRestrictedAndroidFolder =
                        dir.name.equals("Android", ignoreCase = true) &&
                            (child.name.equals("data", ignoreCase = true) ||
                             child.name.equals("obb", ignoreCase = true))
                    if (!isRestrictedAndroidFolder) {
                        walk(child, depth + 1)
                    }
                } else if (child.isFile) {
                    val ext = child.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext in SUPPORTED_EXTENSIONS) {
                        found += PackageFile(child.name, Uri.fromFile(child), child.length(), ext, child.parentFile?.absolutePath ?: "/")
                    }
                }
            }
        }
        roots.filter { it.exists() && it.isDirectory }.forEach { walk(it, 0) }
        return found.distinctBy { it.uri.toString() }.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    private fun scan(tree: Uri) {
        scanJob?.cancel()
        scanning = true
        message = "Поиск пакетов…"
        scanJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { scanFiles(tree) } }
            scanning = false
            result.onSuccess { found ->
                packageFiles = found
                message = if (found.isEmpty()) "Поддерживаемые файлы не найдены" else "Найдено пакетов: ${found.size}"
            }.onFailure {
                message = "Не удалось просканировать папку: ${it.localizedMessage ?: "ошибка доступа"}"
            }
        }
    }

    private fun scanFiles(tree: Uri): List<PackageFile> {
        val found = mutableListOf<PackageFile>()
        var visited = 0
        fun walk(dir: DocumentFile, depth: Int, relativePath: String) {
            if (depth > MAX_SCAN_DEPTH || visited >= MAX_SCANNED_ITEMS) return
            dir.listFiles().forEach { file ->
                if (++visited > MAX_SCANNED_ITEMS) return
                if (file.isDirectory) {
                    val isRestrictedAndroidFolder =
                        dir.name.equals("Android", ignoreCase = true) &&
                            (file.name.equals("data", ignoreCase = true) ||
                             file.name.equals("obb", ignoreCase = true))
                    if (!isRestrictedAndroidFolder) {
                        walk(file, depth + 1, "$relativePath/${file.name ?: "Папка"}")
                    }
                } else {
                    val ext = file.name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT) ?: ""
                    if (ext in SUPPORTED_EXTENSIONS) {
                        found += PackageFile(file.name ?: "Без имени", file.uri, file.length(), ext, relativePath)
                    }
                }
            }
        }
        val root = DocumentFile.fromTreeUri(this, tree)
            ?: throw IllegalStateException("Не удалось открыть выбранную папку")
        walk(root, 0, root.name ?: "Выбранная папка")
        return found.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    private fun install(file: PackageFile) {
        if (installing || scanning) return
        if (!packageManager.canRequestPackageInstalls()) {
            message = "Разрешите установку неизвестных приложений для APK Installer и повторите попытку"
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:$packageName")
                })
            }.onFailure { message = "Не удалось открыть настройки разрешения: ${it.localizedMessage}" }
            return
        }

        installing = true
        message = "Проверка и подготовка пакета…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { installPackage(file) } }
            installing = false
            result.onSuccess { count ->
                message = "Подготовлено компонентов: ${count.installableApks}, включая ресурсные пакеты Unity: ${count.assetPacksIncluded}. Ожидается подтверждение Android."
            }.onFailure {
                message = "Не удалось подготовить установку: ${it.message ?: "неизвестная ошибка"}"
            }
        }
    }

    private fun installPackage(file: PackageFile): InstallPreparationResult {
        val tempDir = File(cacheDir, "install_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val components = if (file.extension == "apk") {
                val apk = copyUriToFile(file.uri, File(tempDir, "selected.apk"))
                listOf(ExtractedApk(apk, "", null, false))
            } else {
                extractApks(file.uri, tempDir)
            }

            require(components.isNotEmpty()) {
                "В архиве не найдено ни одного APK-компонента. Возможно, файл повреждён или формат не поддерживается."
            }
            require(components.size <= MAX_APK_COUNT) { "В архиве слишком много APK-компонентов." }

            val inspected = components.map { component ->
                val info = packageManager.getPackageArchiveInfo(
                    component.file.absolutePath,
                    PackageManager.GET_ACTIVITIES
                )
                if (info == null) {
                    require(component.splitName != null && component.packageName.isNotBlank()) {
                        "Не удалось распознать ${component.file.name} как APK. В архиве отсутствуют метаданные split-компонента."
                    }
                    // Play Asset Delivery APKs have dist:type=\"asset-pack\" and are not
                    // exposed by getPackageArchiveInfo as ordinary installable APKs.
                    ApkPart(component.file, component.packageName, component.splitName, component.isAssetPack)
                } else {
                    info.applicationInfo?.let { appInfo ->
                        appInfo.sourceDir = component.file.absolutePath
                        appInfo.publicSourceDir = component.file.absolutePath
                    }
                    val split = info.splitNames?.firstOrNull() ?: component.splitName
                    ApkPart(
                        component.file,
                        info.packageName,
                        split,
                        component.isAssetPack || (split?.contains("assetpack", ignoreCase = true) == true)
                    )
                }
            }

            val packageNames = inspected.map { it.packageName }.distinct()
            require(packageNames.size == 1) {
                "Архив содержит компоненты разных приложений. Установите каждый пакет отдельно."
            }
            val baseApks = inspected.filter { it.splitName.isNullOrBlank() }
            require(baseApks.size == 1) {
                "Не удалось однозначно определить основной APK (base). Архив неполный или имеет неподдерживаемую структуру."
            }
            val splitNames = inspected.filterNot { it.splitName.isNullOrBlank() }.map { it.splitName!! }
            require(splitNames.distinct().size == splitNames.size) {
                "В архиве обнаружены повторяющиеся split-компоненты."
            }

            val ordered = baseApks + inspected.filterNot { it.splitName.isNullOrBlank() }
            val installer = packageManager.packageInstaller
            val totalBytes = ordered.sumOf { it.file.length() }
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setSize(totalBytes)
                setAppPackageName(packageNames.single())
            }
            val sessionId = installer.createSession(params)
            try {
                installer.openSession(sessionId).use { session ->
                    ordered.forEach { part ->
                        val entryName = if (part.splitName.isNullOrBlank()) {
                            "base.apk"
                        } else {
                            safeName(part.splitName) + ".apk"
                        }
                        part.file.inputStream().use { input ->
                            session.openWrite(entryName, 0, part.file.length()).use { output ->
                                input.copyTo(output)
                                session.fsync(output)
                            }
                        }
                    }
                    val callbackIntent = Intent(this, InstallStatusReceiver::class.java).apply {
                        action = InstallStatusReceiver.ACTION_INSTALL_COMMIT
                    }
                    val flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                        if (Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0
                    val pending = android.app.PendingIntent.getBroadcast(this, sessionId, callbackIntent, flags)
                    session.commit(pending.intentSender)
                }
            } catch (error: Throwable) {
                runCatching { installer.abandonSession(sessionId) }
                throw error
            }
            return InstallPreparationResult(
                ordered.size,
                ordered.count { it.isAssetPack }
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun copyUriToFile(uri: Uri, target: File): File {
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(target).use { output -> input.copyTo(output) }
        } ?: throw IllegalArgumentException("Не удалось прочитать выбранный файл.")
        require(target.length() > 0) { "Выбранный файл пуст." }
        return target
    }

    private fun extractApks(uri: Uri, directory: File): List<ExtractedApk> {
        val archive = File(directory, "package_archive.zip")
        copyUriToFile(uri, archive)
        val output = mutableListOf<ExtractedApk>()
        var total = 0L
        var manifestPackageName = ""
        ZipFile(archive).use { zip ->
            val xapkManifest = zip.getEntry("manifest.json")?.let { entry ->
                zip.getInputStream(entry).bufferedReader().use { reader ->
                    org.json.JSONObject(reader.readText())
                }
            }
            manifestPackageName = xapkManifest?.optString("package_name")
                ?.takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            val splitIds = mutableMapOf<String, String>()
            xapkManifest?.optJSONArray("split_apks")?.let { splits ->
                for (index in 0 until splits.length()) {
                    val split = splits.optJSONObject(index) ?: continue
                    val fileName = split.optString("file")
                    val splitId = split.optString("id")
                    if (fileName.isNotBlank() && splitId.isNotBlank()) {
                        splitIds[fileName.substringAfterLast('/')] = splitId
                    }
                }
            }

            val apkEntries = zip.entries().asSequence()
                .filter { !it.isDirectory && it.name.lowercase(Locale.ROOT).endsWith(".apk") }
                .toList()
            val supportedAbiTokens = Build.SUPPORTED_ABIS.map { it.replace('-', '_') }
            val availableAbiTokens = supportedAbiTokens.filter { token ->
                apkEntries.any { it.name.substringAfterLast('/').contains("config.$token", ignoreCase = true) }
            }
            val selectedAbiToken = availableAbiTokens.firstOrNull()

            for (entry in apkEntries) {
                require(output.size < MAX_APK_COUNT) { "В архиве слишком много APK-компонентов." }
                val originalName = entry.name.substringAfterLast('/').ifBlank { "component.apk" }
                val entryAbi = supportedAbiTokens.firstOrNull { token ->
                    originalName.contains("config.$token", ignoreCase = true)
                }
                if (entryAbi != null && selectedAbiToken != null && entryAbi != selectedAbiToken) {
                    continue
                }

                val splitId = splitIds[originalName]
                val target = File(directory, "part_${output.size}_${safeName(originalName)}")
                try {
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(target).use { out ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                require(total <= MAX_EXTRACTED_BYTES) {
                                    "Распакованный пакет превышает допустимый размер."
                                }
                                out.write(buffer, 0, read)
                            }
                        }
                    }
                } catch (error: java.io.IOException) {
                    target.delete()
                    throw IllegalArgumentException(
                        "Архив XAPK повреждён: не удалось распаковать компонент '$originalName'. " +
                            "Повторно скачайте файл из надёжного источника.",
                        error
                    )
                }

                if (target.length() > 0) {
                    output += ExtractedApk(
                        target,
                        manifestPackageName,
                        splitId?.takeUnless { it == "base" },
                        splitId?.contains("assetpack", ignoreCase = true) == true ||
                            originalName.contains("assetpack", ignoreCase = true)
                    )
                } else {
                    target.delete()
                }
            }
        }

        // Recover omitted XAPK metadata from the base APK and conventional ABI filenames.
        val basePackageName = output.firstNotNullOfOrNull { part ->
            val originalName = part.file.name.replaceFirst(Regex("^part_\\d+_"), "")
            if (inferSplitName(originalName) != null || originalName.contains("assetpack", true)) null
            else runCatching {
                packageManager.getPackageArchiveInfo(part.file.absolutePath, 0)?.packageName
            }.getOrNull()
        }.orEmpty()
        val resolvedPackageName = manifestPackageName.ifBlank { basePackageName }
        for (index in output.indices) {
            val part = output[index]
            val originalName = part.file.name.replaceFirst(Regex("^part_\\d+_"), "")
            output[index] = part.copy(
                packageName = part.packageName.ifBlank { resolvedPackageName },
                splitName = part.splitName ?: inferSplitName(originalName)
            )
        }

        archive.delete()
        return output
    }

    private fun inferSplitName(fileName: String): String? {
        val name = fileName.substringAfterLast('/').removeSuffix(".apk")
        val match = Regex(
            "^(config\\.(?:arm64_v8a|armeabi_v7a|armeabi|x86_64|x86))(?:[-_].*)?$",
            RegexOption.IGNORE_CASE
        ).matchEntire(name)
        return match?.groupValues?.get(1)
    }

    private fun safeName(value: String): String =
        value.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(100).ifBlank { "split" }

    companion object {
        private const val PREFS = "installer_preferences"
        private const val KEY_TREE = "selected_tree_uri"
        private const val MAX_SCAN_DEPTH = 32
        private const val MAX_SCANNED_ITEMS = 100000
        private val SUPPORTED_EXTENSIONS = setOf("apk", "xapk", "apkm", "apks", "apkx")
        private const val MAX_APK_COUNT = 100
        private const val MAX_EXTRACTED_BYTES = 2L * 1024L * 1024L * 1024L
    }
}

private data class ExtractedApk(
    val file: File,
    val packageName: String,
    val splitName: String?,
    val isAssetPack: Boolean
)

private data class ApkPart(
    val file: File,
    val packageName: String,
    val splitName: String?,
    val isAssetPack: Boolean
)

private data class InstallPreparationResult(val installableApks: Int, val assetPacksIncluded: Int)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InstallerScreen(
    files: List<PackageFile>,
    status: String,
    busy: Boolean,
    onChooseFolder: () -> Unit,
    onScanAll: () -> Unit,
    onRefresh: () -> Unit,
    onInstall: (PackageFile) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = files.filter { it.name.contains(query, ignoreCase = true) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("APK Installer") },
                actions = { IconButton(onClick = onRefresh, enabled = !busy) { Icon(Icons.Default.Refresh, "Обновить список") } }
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp)) {
            Spacer(Modifier.height(12.dp))
            Text("Установочные пакеты", style = MaterialTheme.typography.headlineSmall)
            Text("APK, XAPK, APKM, APKS и APKX", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            Button(onClick = onScanAll, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                Icon(Icons.Default.FolderOpen, null)
                Spacer(Modifier.width(8.dp))
                Text("Сканировать всю доступную память")
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = onChooseFolder, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                Text("Выбрать отдельную папку")
            }
            Text("Внимание: папки Android/data и Android/obb не сканируются и полностью пропускаются из-за ограничений Android.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                leadingIcon = { Icon(Icons.Default.Search, null) },
                placeholder = { Text("Поиск файлов") },
                singleLine = true,
                enabled = !busy
            )
            Spacer(Modifier.height(12.dp))
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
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
                        Card(Modifier.fillMaxWidth().clickable(enabled = !busy) { onInstall(file) }) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.InstallMobile, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(file.name, style = MaterialTheme.typography.titleSmall, maxLines = 2)
                                    Text("${file.extension.uppercase(Locale.ROOT)} • ${formatSize(file.size)}", style = MaterialTheme.typography.bodySmall)
                                    Text(file.folderPath, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                TextButton(onClick = { onInstall(file) }, enabled = !busy) { Text("Установить") }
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
