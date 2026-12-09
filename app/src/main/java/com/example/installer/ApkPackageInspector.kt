package com.example.installer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipFile

data class XapkSplitEntry(
    val file: String,
    val id: String
)

data class XapkExpansionEntry(
    val file: String,
    val installLocation: String,
    val installPath: String
)

data class XapkManifestInfo(
    val name: String? = null,
    val packageName: String? = null,
    val versionName: String? = null,
    val versionCode: Long = 0L,
    val minSdk: Int? = null,
    val targetSdk: Int? = null,
    val iconPath: String? = null,
    val splits: List<XapkSplitEntry> = emptyList(),
    val expansions: List<XapkExpansionEntry> = emptyList()
)

data class ApkDetails(
    val fileName: String,
    val appName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val minSdk: Int?,
    val targetSdk: Int?,
    val fileSizeBytes: Long,
    val icon: Drawable?,
    val permissions: List<String>,
    val isBundle: Boolean = false,
    val splitApkNames: List<String> = emptyList(),
    val obbEntries: List<String> = emptyList(),
    val obbInstallPaths: Map<String, String> = emptyMap(),
    val baseApkEntryName: String? = null,
    val sourceFile: File,
    val parseError: String? = null
)

data class InstallPrepResult(
    val sessionId: Int,
    val obbMessage: String? = null
)

object ApkPackageInspector {

    private val VALID_PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    private val KNOWN_ABI_TOKENS = setOf(
        "arm64_v8a", "armeabi_v7a", "armeabi", "x86_64", "x86", "mips", "mips64"
    )

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun parseXapkManifest(jsonText: String): XapkManifestInfo? {
        val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val splits = ArrayList<XapkSplitEntry>()
        obj.optJSONArray("split_apks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val file = item.optString("file").trim()
                if (file.isNotEmpty()) {
                    splits.add(XapkSplitEntry(file = file, id = item.optString("id").trim()))
                }
            }
        }
        val expansions = ArrayList<XapkExpansionEntry>()
        obj.optJSONArray("expansions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val file = item.optString("file").trim()
                if (file.isNotEmpty()) {
                    expansions.add(
                        XapkExpansionEntry(
                            file = file,
                            installLocation = item.optString("install_location").trim(),
                            installPath = item.optString("install_path").trim()
                        )
                    )
                }
            }
        }
        val verCode = when {
            obj.has("version_code") -> {
                val raw = obj.optString("version_code").trim()
                raw.toLongOrNull() ?: obj.optLong("version_code", 0L)
            }
            else -> 0L
        }
        return XapkManifestInfo(
            name = obj.optString("name").ifBlank { obj.optString("app_name") }.ifBlank { null },
            packageName = obj.optString("package_name").ifBlank { obj.optString("pname") }.ifBlank { null },
            versionName = obj.optString("version_name").ifBlank { obj.optString("release_version") }.ifBlank { null },
            versionCode = verCode,
            minSdk = obj.optString("min_sdk_version").trim().toIntOrNull(),
            targetSdk = obj.optString("target_sdk_version").trim().toIntOrNull(),
            iconPath = obj.optString("icon").ifBlank { null },
            splits = splits,
            expansions = expansions
        )
    }

    fun selectCompatibleSplitApks(
        allApkEntries: List<String>,
        baseApkHint: String?,
        supportedAbis: Array<String>
    ): List<String> {
        if (allApkEntries.size <= 1) return allApkEntries

        val normalizedDeviceAbis = supportedAbis.map {
            it.lowercase(Locale.US).replace('-', '_')
        }

        // Identify if any entries are explicit ABI config splits
        val abiTokensPresent = HashSet<String>()
        for (entry in allApkEntries) {
            val abi = extractAbiToken(entry)
            if (abi != null) abiTokensPresent.add(abi)
        }

        val filtered = if (abiTokensPresent.size > 1 && normalizedDeviceAbis.isNotEmpty()) {
            val preferredAbi = normalizedDeviceAbis.firstOrNull { it in abiTokensPresent }
            allApkEntries.filter { entry ->
                val abi = extractAbiToken(entry)
                abi == null || abi == preferredAbi || (preferredAbi == null && abi in normalizedDeviceAbis)
            }
        } else {
            allApkEntries
        }

        val finalList = if (filtered.isNotEmpty()) filtered else allApkEntries
        // Put base APK first so PackageInstaller writes base.apk cleanly at index 0
        return if (baseApkHint != null && baseApkHint in finalList) {
            listOf(baseApkHint) + finalList.filter { it != baseApkHint }
        } else {
            finalList
        }
    }

    private fun extractAbiToken(entryName: String): String? {
        val fileName = entryName.substringAfterLast('/').lowercase(Locale.US)
        for (token in KNOWN_ABI_TOKENS) {
            if (fileName.contains("config.$token") ||
                fileName.contains("-$token.") ||
                fileName.contains("_$token.")
            ) {
                return token
            }
        }
        return null
    }

    suspend fun inspectApk(
        context: Context,
        apkFile: File,
        displayName: String = apkFile.name
    ): ApkDetails = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val pkgInfo = getArchiveInfoCompat(pm, apkFile.absolutePath)
        if (pkgInfo == null) {
            return@withContext ApkDetails(
                fileName = displayName,
                appName = displayName.substringBeforeLast('.'),
                packageName = "Unknown package",
                versionName = "—",
                versionCode = 0L,
                minSdk = null,
                targetSdk = null,
                fileSizeBytes = apkFile.length(),
                icon = null,
                permissions = emptyList(),
                sourceFile = apkFile,
                parseError = "Could not parse APK metadata. File may be corrupted or incomplete."
            )
        }

        val appInfo = pkgInfo.applicationInfo
        var label = displayName.substringBeforeLast('.')
        var icon: Drawable? = null
        if (appInfo != null) {
            appInfo.sourceDir = apkFile.absolutePath
            appInfo.publicSourceDir = apkFile.absolutePath
            label = runCatching { appInfo.loadLabel(pm).toString() }.getOrDefault(label)
            icon = runCatching { appInfo.loadIcon(pm) }.getOrNull()
        }

        val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.versionCode.toLong()
        }
        val minSdk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && appInfo != null) {
            appInfo.minSdkVersion
        } else {
            null
        }
        val targetSdk = appInfo?.targetSdkVersion
        val perms = pkgInfo.requestedPermissions?.toList().orEmpty()

        ApkDetails(
            fileName = displayName,
            appName = label,
            packageName = pkgInfo.packageName ?: "Unknown",
            versionName = pkgInfo.versionName ?: "—",
            versionCode = verCode,
            minSdk = minSdk,
            targetSdk = targetSdk,
            fileSizeBytes = apkFile.length(),
            icon = icon,
            permissions = perms,
            isBundle = false,
            sourceFile = apkFile
        )
    }

    suspend fun inspectXapkBundle(
        context: Context,
        bundleFile: File,
        displayName: String = bundleFile.name
    ): ApkDetails = withContext(Dispatchers.IO) {
        runCatching {
            ZipFile(bundleFile).use { zip ->
                var appName = displayName.substringBeforeLast('.')
                var pkgName = "Unknown bundle"
                var versionName = "—"
                var versionCode = 0L
                var minSdk: Int? = null
                var targetSdk: Int? = null
                var icon: Drawable? = null
                val apkNames = ArrayList<String>()
                val obbNames = ArrayList<String>()
                var explicitBaseApk: String? = null
                var fallbackNonConfigApk: String? = null
                var manifestInfo: XapkManifestInfo? = null
                var iconEntryName: String? = null

                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val normalizedName = entry.name.replace('\\', '/')
                    val lower = normalizedName.lowercase(Locale.US)
                    val simpleName = lower.substringAfterLast('/')
                    when {
                        simpleName == "manifest.json" || simpleName == "info.json" -> {
                            val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                            manifestInfo = parseXapkManifest(text) ?: manifestInfo
                        }

                        simpleName == "icon.png" || simpleName == "icon.webp" -> {
                            if (iconEntryName == null) iconEntryName = entry.name
                        }

                        lower.endsWith(".apk") -> {
                            apkNames.add(entry.name)
                            if (simpleName == "base.apk") {
                                explicitBaseApk = entry.name
                            } else if (fallbackNonConfigApk == null && !simpleName.contains("config.")) {
                                fallbackNonConfigApk = entry.name
                            }
                        }

                        lower.endsWith(".obb") -> {
                            obbNames.add(entry.name)
                        }
                    }
                }

                val obbInstallPaths = LinkedHashMap<String, String>()
                if (manifestInfo != null) {
                    manifestInfo.name?.let { appName = it }
                    manifestInfo.packageName?.let { pkgName = it }
                    manifestInfo.versionName?.let { versionName = it }
                    if (manifestInfo.versionCode > 0L) versionCode = manifestInfo.versionCode
                    if (manifestInfo.minSdk != null) minSdk = manifestInfo.minSdk
                    if (manifestInfo.targetSdk != null) targetSdk = manifestInfo.targetSdk
                    manifestInfo.iconPath?.let { iconPath ->
                        if (zip.getEntry(iconPath) != null) {
                            iconEntryName = iconPath
                        }
                    }

                    val manifestBaseFile = manifestInfo.splits
                        .firstOrNull { it.id.equals("base", ignoreCase = true) }
                        ?.file
                        ?: manifestInfo.splits.firstOrNull { !it.file.contains("config.", ignoreCase = true) }?.file
                    if (manifestBaseFile != null) {
                        val matched = apkNames.firstOrNull {
                            it.equals(manifestBaseFile, ignoreCase = true) ||
                                it.substringAfterLast('/').equals(manifestBaseFile.substringAfterLast('/'), ignoreCase = true)
                        }
                        if (matched != null) explicitBaseApk = matched
                    }

                    for (exp in manifestInfo.expansions) {
                        if (exp.installPath.isNotBlank()) {
                            obbInstallPaths[exp.file] = exp.installPath
                        }
                    }
                }

                val resolvedBaseApk = explicitBaseApk
                    ?: apkNames.firstOrNull {
                        pkgName != "Unknown bundle" &&
                            it.substringAfterLast('/').equals("$pkgName.apk", ignoreCase = true)
                    }
                    ?: fallbackNonConfigApk
                    ?: apkNames.firstOrNull()

                if (iconEntryName != null) {
                    val iconEntry = zip.getEntry(iconEntryName)
                    if (iconEntry != null) {
                        val bmp = zip.getInputStream(iconEntry).use { BitmapFactory.decodeStream(it) }
                        if (bmp != null) {
                            icon = BitmapDrawable(context.resources, bmp)
                        }
                    }
                }

                // Always inspect base APK if packageName, icon, SDKs, or permissions are missing
                var permissions = emptyList<String>()
                if (resolvedBaseApk != null) {
                    val tempApk = File.createTempFile("inspect_base_", ".apk", context.cacheDir)
                    try {
                        zip.getEntry(resolvedBaseApk)?.let { entry ->
                            zip.getInputStream(entry).use { input ->
                                FileOutputStream(tempApk).use { output ->
                                    input.copyTo(output)
                                }
                            }
                            val baseInfo = inspectApk(context, tempApk, resolvedBaseApk)
                            if (baseInfo.parseError == null) {
                                if (pkgName == "Unknown bundle" || !VALID_PACKAGE_REGEX.matches(pkgName)) {
                                    pkgName = baseInfo.packageName
                                }
                                if (appName == displayName.substringBeforeLast('.')) appName = baseInfo.appName
                                if (versionName == "—") versionName = baseInfo.versionName
                                if (versionCode == 0L) versionCode = baseInfo.versionCode
                                if (minSdk == null) minSdk = baseInfo.minSdk
                                if (targetSdk == null) targetSdk = baseInfo.targetSdk
                                if (icon == null) icon = baseInfo.icon
                                permissions = baseInfo.permissions
                            }
                        }
                    } finally {
                        tempApk.delete()
                    }
                }

                ApkDetails(
                    fileName = displayName,
                    appName = appName,
                    packageName = pkgName,
                    versionName = versionName,
                    versionCode = versionCode,
                    minSdk = minSdk,
                    targetSdk = targetSdk,
                    fileSizeBytes = bundleFile.length(),
                    icon = icon,
                    permissions = permissions,
                    isBundle = true,
                    splitApkNames = apkNames,
                    obbEntries = obbNames,
                    obbInstallPaths = obbInstallPaths,
                    baseApkEntryName = resolvedBaseApk,
                    sourceFile = bundleFile,
                    parseError = if (apkNames.isEmpty()) "No APK files found inside this bundle." else null
                )
            }
        }.getOrElse { err ->
            ApkDetails(
                fileName = displayName,
                appName = displayName.substringBeforeLast('.'),
                packageName = "Unknown bundle",
                versionName = "—",
                versionCode = 0L,
                minSdk = null,
                targetSdk = null,
                fileSizeBytes = bundleFile.length(),
                icon = null,
                permissions = emptyList(),
                isBundle = true,
                sourceFile = bundleFile,
                parseError = err.message ?: "Unable to read XAPK/bundle archive."
            )
        }
    }

    suspend fun installPackage(
        context: Context,
        details: ApkDetails,
        onSessionCreated: (Int) -> Unit,
        onProgress: (status: String, percent: Int) -> Unit
    ): Result<InstallPrepResult> = withContext(Dispatchers.IO) {
        val stagingDir = File(context.cacheDir, "apk_stage_${System.currentTimeMillis()}").apply { mkdirs() }
        runCatching {
            val apkFiles = ArrayList<File>()
            var obbNotice: String? = null

            if (!details.isBundle) {
                onProgress("Preparing APK package…", 15)
                if (!details.sourceFile.exists() || details.sourceFile.length() <= 0L) {
                    throw IllegalStateException("APK file is unavailable or empty.")
                }
                apkFiles.add(details.sourceFile)
            } else {
                onProgress("Extracting split APKs from bundle…", 10)
                val extractedObbs = ArrayList<Pair<String, File>>()
                ZipFile(details.sourceFile).use { zip ->
                    val allEntries = zip.entries().toList().filter { !it.isDirectory }
                    val allApkNames = allEntries
                        .filter { it.name.endsWith(".apk", ignoreCase = true) }
                        .map { it.name }
                    if (allApkNames.isEmpty()) {
                        throw IllegalStateException("No APK files found inside bundle")
                    }

                    val selectedApkNames = selectCompatibleSplitApks(
                        allApkEntries = allApkNames,
                        baseApkHint = details.baseApkEntryName,
                        supportedAbis = Build.SUPPORTED_ABIS ?: emptyArray()
                    ).toSet()

                    val obbEntries = allEntries.filter { it.name.endsWith(".obb", ignoreCase = true) }
                    val entriesToExtract = ArrayList<java.util.zip.ZipEntry>()

                    // Ensure base APK is extracted first
                    val orderedApkNames = selectCompatibleSplitApks(
                        allApkEntries = allApkNames,
                        baseApkHint = details.baseApkEntryName,
                        supportedAbis = Build.SUPPORTED_ABIS ?: emptyArray()
                    )
                    for (name in orderedApkNames) {
                        if (name in selectedApkNames) {
                            zip.getEntry(name)?.let { entriesToExtract.add(it) }
                        }
                    }
                    entriesToExtract.addAll(obbEntries)

                    val buffer = ByteArray(64 * 1024)
                    entriesToExtract.forEachIndexed { index, entry ->
                        currentCoroutineContext().ensureActive()
                        val safeName = File(entry.name.replace('\\', '/')).name
                        val outFile = File(stagingDir, "${index}_$safeName")
                        zip.getInputStream(entry).use { input ->
                            BufferedOutputStream(FileOutputStream(outFile)).use { output ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                        if (safeName.lowercase(Locale.US).endsWith(".apk")) {
                            apkFiles.add(outFile)
                        } else if (safeName.lowercase(Locale.US).endsWith(".obb")) {
                            extractedObbs.add(entry.name to outFile)
                        }
                        val pct = 10 + ((index + 1) * 40 / entriesToExtract.size.coerceAtLeast(1))
                        onProgress("Extracted $safeName", pct)
                    }
                }

                if (extractedObbs.isNotEmpty()) {
                    onProgress("Placing OBB expansion files…", 52)
                    obbNotice = placeObbFilesSafely(
                        packageName = details.packageName,
                        obbs = extractedObbs,
                        obbInstallPaths = details.obbInstallPaths
                    )
                }
            }

            if (apkFiles.isEmpty()) {
                throw IllegalStateException("No installable APK files found")
            }

            onProgress("Creating Android install session…", 58)
            val totalApkBytes = apkFiles.sumOf { it.length() }.coerceAtLeast(1L)
            val pkgInstaller = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL
            ).apply {
                if (VALID_PACKAGE_REGEX.matches(details.packageName)) {
                    setAppPackageName(details.packageName)
                }
                setSize(totalApkBytes)
            }

            val sessionId = pkgInstaller.createSession(params)
            val session = pkgInstaller.openSession(sessionId)
            var bytesCopied = 0L
            val buffer = ByteArray(64 * 1024)

            try {
                apkFiles.forEachIndexed { index, apk ->
                    currentCoroutineContext().ensureActive()
                    val splitName = if (index == 0) {
                        "base.apk"
                    } else {
                        "split_$index.apk"
                    }
                    session.openWrite(splitName, 0, apk.length()).use { out ->
                        BufferedInputStream(FileInputStream(apk)).use { input ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                                bytesCopied += read
                                val pct = 60 + ((bytesCopied * 35L) / totalApkBytes).toInt().coerceIn(0, 35)
                                onProgress("Staging ${apk.name}…", pct)
                            }
                        }
                        session.fsync(out)
                    }
                }

                onProgress("Requesting Android installer confirmation…", 98)
                val callbackIntent = Intent(context, InstallStatusReceiver::class.java).apply {
                    action = InstallStatusReceiver.ACTION_INSTALL_STATUS
                    setPackage(context.packageName)
                }
                val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callbackIntent,
                    pendingFlags
                )

                // Register activeSessionId BEFORE commit so instant STATUS_PENDING_USER_ACTION is never missed
                onSessionCreated(sessionId)
                session.commit(pendingIntent.intentSender)
                session.close()
                InstallPrepResult(sessionId = sessionId, obbMessage = obbNotice)
            } catch (t: Throwable) {
                runCatching { session.abandon() }
                throw t
            }
        }.also {
            runCatching { stagingDir.deleteRecursively() }
        }
    }

    @Suppress("DEPRECATION")
    private fun placeObbFilesSafely(
        packageName: String,
        obbs: List<Pair<String, File>>,
        obbInstallPaths: Map<String, String>
    ): String {
        val safePkg = packageName.takeIf { VALID_PACKAGE_REGEX.matches(it) } ?: "extracted_app"
        val extRoot = Environment.getExternalStorageDirectory()
        val extCanonical = runCatching { extRoot.canonicalPath }.getOrNull()

        var directSuccessCount = 0
        val failedObbs = ArrayList<Pair<String, File>>()

        for ((entryPath, tempObb) in obbs) {
            val mappedRel = obbInstallPaths[entryPath]?.replace('\\', '/')?.trimStart('/')
            val obbName = File(entryPath.replace('\\', '/')).name
            val directTarget = if (!mappedRel.isNullOrBlank() && extCanonical != null) {
                val candidate = File(extRoot, mappedRel)
                val candCanon = runCatching { candidate.canonicalPath }.getOrNull()
                if (candCanon != null && candCanon.startsWith("$extCanonical${File.separator}")) {
                    candidate
                } else {
                    File(extRoot, "Android/obb/$safePkg/$obbName")
                }
            } else {
                File(extRoot, "Android/obb/$safePkg/$obbName")
            }

            val copiedDirectly = runCatching {
                directTarget.parentFile?.mkdirs()
                tempObb.copyTo(directTarget, overwrite = true)
                directTarget.exists() && directTarget.length() == tempObb.length()
            }.getOrDefault(false)

            if (copiedDirectly) {
                directSuccessCount++
            } else {
                failedObbs.add(entryPath to tempObb)
            }
        }

        if (failedObbs.isEmpty()) {
            return "Placed $directSuccessCount OBB file(s) into Android/obb/$safePkg."
        }

        // Respect Android 11+ scoped storage: never attempt restricted writes; place in Download/TextPad_OBB/
        val fallbackDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "TextPad_OBB/$safePkg"
        ).apply { mkdirs() }
        var fallbackCount = 0
        for ((entryPath, tempObb) in failedObbs) {
            val obbName = File(entryPath.replace('\\', '/')).name
            val ok = runCatching {
                val out = File(fallbackDir, obbName)
                tempObb.copyTo(out, overwrite = true)
                out.exists() && out.length() == tempObb.length()
            }.getOrDefault(false)
            if (ok) fallbackCount++
        }

        return buildString {
            if (directSuccessCount > 0) {
                append("Placed $directSuccessCount OBB(s) in Android/obb/$safePkg. ")
            }
            append(
                "Android scoped storage restricts direct writes to Android/obb. " +
                    "Saved $fallbackCount OBB file(s) to Download/TextPad_OBB/$safePkg."
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun getArchiveInfoCompat(pm: PackageManager, path: String): PackageInfo? {
        val flags = PackageManager.GET_PERMISSIONS
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getPackageArchiveInfo(path, flags)
        }
    }
}
