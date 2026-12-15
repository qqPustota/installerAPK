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
import java.security.MessageDigest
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
                message = "Подготовлено APK-компонентов: $count. Ожидается подтверждение Android."
            }.onFailure {
                message = "Не удалось подготовить установку: ${it.message ?: "неизвестная ошибка"}"
            }
        }
    }

    private fun installPackage(file: PackageFile): Int {
        val tempDir = File(cacheDir, "install_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val apkFiles = if (file.extension == "apk") {
                listOf(copyUriToFile(file.uri, File(tempDir, "selected.apk")))
            } else {
                extractApks(file.uri, tempDir)
            }

            require(apkFiles.isNotEmpty()) {
                "В архиве не найдено ни одного APK. Возможно, формат не поддерживается или файл повреждён."
            }
            require(apkFiles.size <= MAX_APK_COUNT) { "В архиве слишком много APK-компонентов." }

            // Некоторые прошивки Android не возвращают PackageInfo для отдельных split APK,
            // хотя это полноценные APK. Сначала определяем базовый APK, а для split-компонентов
            // используем имя split из манифеста или стандартное имя файла config.*.
            val parsedInfos = apkFiles.associateWith { apk ->
                val signingFlag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
                    else PackageManager.GET_SIGNATURES
                val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA or signingFlag
                packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
            }
            fun sourceName(apk: File): String = apk.name.substringAfter("__", apk.name)
            val baseEntry = parsedInfos.entries.firstOrNull { (apk, info) ->
                info != null && info.splitNames.isNullOrEmpty() && inferSplitName(sourceName(apk)) == null
            } ?: throw IllegalArgumentException(
                "Не удалось прочитать основной APK. Проверьте, что архив содержит исходный base APK."
            )
            val baseFile = baseEntry.key
            val baseInfo = baseEntry.value!!
            val baseVersion = if (Build.VERSION.SDK_INT >= 28) baseInfo.longVersionCode else baseInfo.versionCode.toLong()
            val baseSignerDigests = readSignerDigests(baseFile)
            val baseMinSdk = baseInfo.applicationInfo?.minSdkVersion ?: 1

            val inspected = apkFiles.map { apk ->
                val info = parsedInfos[apk]
                val isBase = apk == baseFile
                val originalName = sourceName(apk)
                val splitName = if (isBase) null else
                    info?.splitNames?.firstOrNull() ?: inferSplitName(originalName)
                require(isBase || !splitName.isNullOrBlank()) {
                    "Не удалось определить тип APK-компонента «$originalName». Файл не похож на base или split APK."
                }
                if (!isBase && info != null) {
                    require(info.packageName == baseInfo.packageName) {
                        "Компонент «$originalName» относится к другому приложению."
                    }
                    val partVersion = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
                    require(partVersion == baseVersion) {
                        "Компонент «$originalName» имеет другую версию приложения."
                    }
                    val partSigners = runCatching { readSignerDigests(apk) }.getOrDefault(emptySet())
                    require(partSigners.isEmpty() || partSigners == baseSignerDigests) {
                        "Цифровая подпись компонента «$originalName» не совпадает с основной."
                    }
                }
                ApkPart(
                    apk,
                    baseInfo.packageName,
                    splitName,
                    originalName,
                    baseVersion,
                    if (isBase) baseSignerDigests else emptySet(),
                    baseMinSdk
                )
            }
            val packageNames = inspected.map { it.packageName }.distinct()
            require(packageNames.size == 1) {
                "Архив содержит APK разных приложений. Установите каждый пакет отдельно."
            }
            val versions = inspected.map { it.versionCode }.distinct()
            require(versions.size == 1) {
                "APK-компоненты имеют разные версии приложения. Архив собран некорректно."
            }
            val signerSets = inspected.map { it.signerDigests }.filter { it.isNotEmpty() }.distinct()
            require(signerSets.size <= 1) {
                "Цифровые подписи APK-компонентов не совпадают. Установка отменена."
            }
            require(inspected.first { it.splitName.isNullOrBlank() }.signerDigests.isNotEmpty()) {
                "Не удалось проверить цифровую подпись основного APK."
            }
            val minSdk = inspected.maxOf { it.minSdkVersion }
            require(Build.VERSION.SDK_INT >= minSdk) {
                "Приложению требуется Android API $minSdk, а на устройстве API ${Build.VERSION.SDK_INT}."
            }
            val baseApks = inspected.filter { it.splitName.isNullOrBlank() }
            require(baseApks.size == 1) {
                "Не удалось однозначно определить основной APK (base). Архив неполный или имеет неподдерживаемую структуру."
            }
            val splitNames = inspected.filterNot { it.splitName.isNullOrBlank() }.map { it.splitName!! }
            require(splitNames.distinct().size == splitNames.size) {
                "В архиве обнаружены повторяющиеся split-компоненты APK."
            }

            val ordered = selectCompatibleApks(
                baseApks.single(),
                inspected.filterNot { it.splitName.isNullOrBlank() }
            )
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
                        val entryName = if (part.splitName.isNullOrBlank()) "base.apk" else safeName(part.splitName) + ".apk"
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
                        if (android.os.Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0
                    val pending = android.app.PendingIntent.getBroadcast(this, sessionId, callbackIntent, flags)
                    session.commit(pending.intentSender)
                }
            } catch (error: Throwable) {
                runCatching { installer.abandonSession(sessionId) }
                throw error
            }
            return ordered.size
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun readSignerDigests(apk: File): Set<String> {
        val info = if (Build.VERSION.SDK_INT >= 28) {
            packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
        } ?: throw IllegalArgumentException("Не удалось прочитать подпись ${apk.name}.")
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        return signatures?.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { byte -> "%02x".format(byte) }
        }?.toSet().orEmpty()
    }
    private fun selectCompatibleApks(base: ApkPart, splits: List<ApkPart>): List<ApkPart> {
    fun descriptor(part: ApkPart): String =
        "${part.splitName.orEmpty()} ${part.sourceName}".lowercase(Locale.ROOT)

    val abiTokens = linkedMapOf(
        "arm64_v8a" to "arm64-v8a",
        "armeabi_v7a" to "armeabi-v7a",
        "armeabi" to "armeabi",
        "x86_64" to "x86_64",
        "x86" to "x86"
    )
    val abiRegex = Regex("(?<![a-z0-9])(arm64[-_]v8a|armeabi[-_]v7a|armeabi|x86_64|x86)(?![a-z0-9])")
    fun abiOf(part: ApkPart): String? {
        val token = abiRegex.find(descriptor(part))?.groupValues?.getOrNull(1)
            ?.replace('-', '_') ?: return null
        return abiTokens[token]
    }

    val densityValues = linkedMapOf(
        "ldpi" to 120, "mdpi" to 160, "tvdpi" to 213, "hdpi" to 240,
        "xhdpi" to 320, "xxhdpi" to 480, "xxxhdpi" to 640
    )
    val densityRegex = Regex("(?<![a-z0-9])(xxxhdpi|xxhdpi|xhdpi|tvdpi|hdpi|mdpi|ldpi)(?![a-z0-9])")
    fun densityOf(part: ApkPart): Int? =
        densityRegex.find(descriptor(part))?.groupValues?.getOrNull(1)?.let(densityValues::get)

    val abiSplits = splits.filter { abiOf(it) != null }
    val selectedAbi = if (abiSplits.isEmpty()) null else {
        val available = abiSplits.mapNotNull(::abiOf).toSet()
        Build.SUPPORTED_ABIS.firstOrNull { it in available }
            ?: throw IllegalArgumentException(
                "В архиве есть APK для архитектур ${available.joinToString()}, " +
                    "но они не подходят устройству (${Build.SUPPORTED_ABIS.joinToString()})."
            )
    }

    val densitySplits = splits.filter { densityOf(it) != null }
    val selectedDensity = if (densitySplits.isEmpty()) null else {
        val targetDpi = resources.displayMetrics.densityDpi.coerceAtLeast(1)
        densitySplits.mapNotNull(::densityOf).distinct()
            .minByOrNull { kotlin.math.abs(kotlin.math.ln(it.toDouble() / targetDpi.toDouble())) }
            ?: throw IllegalArgumentException("Не удалось подобрать APK-компонент для плотности экрана.")
    }

    val compatible = splits.filter { part ->
        val abi = abiOf(part)
        val density = densityOf(part)
        (abi == null || abi == selectedAbi) &&
            (density == null || density == selectedDensity)
    }
    return listOf(base) + compatible
}

    private fun copyUriToFile(uri: Uri, target: File): File {
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(target).use { output -> input.copyTo(output) }
        } ?: throw IllegalArgumentException("Не удалось прочитать выбранный файл.")
        require(target.length() > 0) { "Выбранный файл пуст." }
        return target
    }

    private fun extractApks(uri: Uri, directory: File): List<File> {
        val archive = File(directory, "package_archive.zip")
        copyUriToFile(uri, archive)
        val output = mutableListOf<File>()
        var total = 0L
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory || !entry.name.lowercase(Locale.ROOT).endsWith(".apk")) continue
                require(output.size < MAX_APK_COUNT) { "В архиве слишком много APK-компонентов." }
                val target = File(directory, "${output.size}__${safeName(File(entry.name).name)}")
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(target).use { out ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            require(total <= MAX_EXTRACTED_BYTES) { "Распакованный пакет превышает допустимый размер." }
                            out.write(buffer, 0, read)
                        }
                    }
                }
                if (target.length() > 0) output += target else target.delete()
            }
        }
        archive.delete()
        return output
    }

    private fun inferSplitName(fileName: String): String? {
        val raw = File(fileName).name.removeSuffix(".apk")
        // XAPK обычно добавляет числовой идентификатор после имени split:
        // config.arm64_v8a-90000224.apk -> config.arm64_v8a
        val normalized = raw.replace(Regex("-[0-9]{5,}$"), "")
        return when {
            normalized.startsWith("split_config.", ignoreCase = true) -> normalized.removePrefix("split_")
            normalized.startsWith("config.", ignoreCase = true) -> normalized
            normalized.startsWith("split_", ignoreCase = true) -> normalized.removePrefix("split_")
            else -> null
        }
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

private data class ApkPart(
    val file: File,
    val packageName: String,
    val splitName: String?,
    val sourceName: String = file.name,
    val versionCode: Long,
    val signerDigests: Set<String>,
    val minSdkVersion: Int
)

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
