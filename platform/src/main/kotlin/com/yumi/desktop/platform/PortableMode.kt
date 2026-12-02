package com.yumi.desktop.platform

import java.io.File
import java.nio.file.Files

enum class PlatformOs { Windows, Linux, Mac }

enum class PortableReadOnlyReason {
    None,
    AppTranslocation,
    ReadOnlyDirectory,
}

data class PortableEnvironment(
    val enabled: Boolean,
    val rootDirectory: File?,
    val dataDirectory: File?,
    val readOnlyReason: PortableReadOnlyReason = PortableReadOnlyReason.None,
    val markerFile: File? = null,
) {
    val isReadOnly: Boolean get() = readOnlyReason != PortableReadOnlyReason.None
    val canSelfUpdate: Boolean get() = enabled && rootDirectory != null && readOnlyReason == PortableReadOnlyReason.None
}

class PortableFeatureUnavailableException(message: String) : IllegalStateException(message)

object PortableDetector {
    const val MARKER_FILE_NAME = "yumi.portable"
    const val ENV_PORTABLE = "YUMI_PORTABLE"
    const val ENV_PORTABLE_DIR = "YUMI_PORTABLE_DIR"
    const val PROP_PORTABLE = "yumi.portable"
    const val PROP_PORTABLE_DIR = "yumi.portableDir"
    const val PROP_APP_PATH = "yumi.appPath"

    fun currentOs(osName: String = System.getProperty("os.name").orEmpty()): PlatformOs = when {
        osName.startsWith("Windows", ignoreCase = true) -> PlatformOs.Windows
        osName.equals("Mac OS X", ignoreCase = true) || osName.contains("Darwin", ignoreCase = true) -> PlatformOs.Mac
        else -> PlatformOs.Linux
    }

    fun isTruthy(raw: String?): Boolean = when (raw?.trim()?.lowercase()) {
        "1", "true", "yes", "on" -> true
        else -> false
    }

    fun isMacAppTranslocated(path: String): Boolean {
        if (path.isBlank()) return false
        val normalized = path.replace('\\', '/')
        return normalized.contains("/AppTranslocation/", ignoreCase = true)
    }

    /** Returns the `.app` bundle root when [appPath] points to `.../Name.app/Contents/MacOS/<bin>`. */
    internal fun macAppBundle(appPath: File?): File? {
        val exeDir = appPath?.parentFile ?: return null
        if (!exeDir.name.equals("MacOS", ignoreCase = true)) return null
        val contents = exeDir.parentFile ?: return null
        if (!contents.name.equals("Contents", ignoreCase = true)) return null
        val bundle = contents.parentFile ?: return null
        return bundle.takeIf { it.name.endsWith(".app", ignoreCase = true) }
    }

    internal fun findMarker(os: PlatformOs, appPath: File?): Pair<File, File>? {
        val exeDir = appPath?.parentFile ?: return null
        return when (os) {
            PlatformOs.Windows -> {
                val marker = File(exeDir, MARKER_FILE_NAME)
                if (marker.isFile) marker to exeDir else null
            }
            PlatformOs.Linux -> {
                val candidates = listOfNotNull(
                    exeDir,
                    exeDir.parentFile,
                    exeDir.parentFile?.parentFile,
                )
                for (dir in candidates) {
                    val marker = File(dir, MARKER_FILE_NAME)
                    if (marker.isFile) return marker to dir
                }
                null
            }
            PlatformOs.Mac -> {
                val bundle = macAppBundle(appPath)
                if (bundle != null) {
                    val parent = bundle.parentFile
                    if (parent != null) {
                        val sibling = File(parent, MARKER_FILE_NAME)
                        if (sibling.isFile) return sibling to parent
                        val inside = File(bundle, "Contents/Resources/$MARKER_FILE_NAME")
                        if (inside.isFile) return inside to parent
                    }
                }
                val direct = File(exeDir, MARKER_FILE_NAME)
                if (direct.isFile) direct to exeDir else null
            }
        }
    }

    internal fun defaultPortableRoot(os: PlatformOs, appPath: File?, workingDir: File): File {
        if (appPath == null) return canonicalOrAbsolute(workingDir)
        val exeDir = appPath.parentFile ?: return canonicalOrAbsolute(workingDir)
        val root = when (os) {
            PlatformOs.Windows -> exeDir
            PlatformOs.Linux -> if (exeDir.name == "bin" && exeDir.parentFile != null) exeDir.parentFile else exeDir
            PlatformOs.Mac -> macAppBundle(appPath)?.parentFile ?: exeDir
        }
        return canonicalOrAbsolute(root)
    }

    fun isDirectoryWritable(root: File): Boolean = runCatching {
        val dataDir = File(root, "data")
        val target = when {
            dataDir.isDirectory -> dataDir
            dataDir.exists() -> return@runCatching false
            root.isDirectory -> root
            else -> {
                if (!root.mkdirs()) return@runCatching false
                root
            }
        }
        val probe = Files.createTempFile(target.toPath(), ".yumi-portable-probe-", null)
        Files.deleteIfExists(probe)
        true
    }.getOrDefault(false)

    fun detect(
        os: PlatformOs = currentOs(),
        appPath: File? = System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: System.getProperty(PROP_APP_PATH)?.takeIf { it.isNotBlank() }?.let(::File),
        workingDir: File = File(".").absoluteFile,
        env: (String) -> String? = System::getenv,
        prop: (String) -> String? = System::getProperty,
        cliPortable: Boolean = false,
        writableCheck: (File) -> Boolean = ::isDirectoryWritable,
        tempDirFactory: () -> File = { Files.createTempDirectory("yumi-portable-readonly-").toFile() },
    ): PortableEnvironment {
        val explicitRootRaw = prop(PROP_PORTABLE_DIR)?.takeIf { it.isNotBlank() }
            ?: env(ENV_PORTABLE_DIR)?.takeIf { it.isNotBlank() }
        val forced = cliPortable ||
            isTruthy(prop(PROP_PORTABLE)) ||
            isTruthy(env(ENV_PORTABLE)) ||
            explicitRootRaw != null
        val markerMatch = findMarker(os, appPath)
        if (!forced && markerMatch == null) {
            return PortableEnvironment(enabled = false, rootDirectory = null, dataDirectory = null)
        }
        val root = canonicalOrAbsolute(
            explicitRootRaw?.let(::File)
                ?: markerMatch?.second
                ?: defaultPortableRoot(os, appPath, workingDir),
        )
        val appPathCanonical = appPath?.let(::canonicalOrAbsolute)?.path.orEmpty()
        if (os == PlatformOs.Mac && (isMacAppTranslocated(appPathCanonical) || isMacAppTranslocated(root.path))) {
            return PortableEnvironment(
                enabled = true,
                rootDirectory = root,
                dataDirectory = tempDirFactory(),
                readOnlyReason = PortableReadOnlyReason.AppTranslocation,
                markerFile = markerMatch?.first,
            )
        }
        if (!writableCheck(root)) {
            return PortableEnvironment(
                enabled = true,
                rootDirectory = root,
                dataDirectory = tempDirFactory(),
                readOnlyReason = PortableReadOnlyReason.ReadOnlyDirectory,
                markerFile = markerMatch?.first,
            )
        }
        return PortableEnvironment(
            enabled = true,
            rootDirectory = root,
            dataDirectory = File(root, "data"),
            readOnlyReason = PortableReadOnlyReason.None,
            markerFile = markerMatch?.first,
        )
    }

    internal fun canonicalOrAbsolute(file: File): File = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
}
