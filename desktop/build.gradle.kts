import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
plugins { kotlin("jvm"); id("org.jetbrains.kotlin.plugin.compose"); id("org.jetbrains.compose") }

// The release version, as the four-file version gate reads it.
val releaseVersion = "1.3.6"
kotlin {
    jvmToolchain(21)
    compilerOptions.freeCompilerArgs.addAll(
        "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
        "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi"
    )
}
dependencies {
    implementation(project(":logic")); implementation(project(":platform"))
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.11.0-alpha07")
    implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    testImplementation(kotlin("test"))
    testImplementation(compose.desktop.uiTestJUnit4)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

// The tunnel service binary rides inside the package, in the resources directory the launcher
// names at runtime (compose.application.resources.dir); see DesktopPlatform.serviceExecutable.
// Which binary depends on the host the package is built on — jpackage cannot cross-compile —
// and the build scripts put it in runtime/ before calling any packaging task.
val hostOs = System.getProperty("os.name").lowercase()
val serviceOs = when {
    "win" in hostOs -> "windows"
    "mac" in hostOs -> "macos"
    else -> "linux"
}
val serviceName = if ("win" in hostOs) "yumi-service.exe" else "yumi-service"
val isUnixHost = serviceOs != "windows"
val isMacHost = serviceOs == "macos"
val isLinuxHost = serviceOs == "linux"

fun ensureExecutableUnix(file: File) {
    if (!file.isFile) return
    runCatching {
        Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
    }
    file.setExecutable(true, false)
    check(file.canExecute()) { "Failed to mark bundled service binary executable: ${file.absolutePath}" }
}

val stageServiceBinary = tasks.register<Copy>("stageServiceBinary") {
    from(rootProject.layout.projectDirectory.file("runtime/$serviceName"))
    into(layout.projectDirectory.dir("resources/$serviceOs/service"))
    rename { serviceName }
    if (isUnixHost) {
        doLast {
            ensureExecutableUnix(destinationDir.resolve(serviceName))
        }
    }
}
tasks.configureEach {
    if (name in setOf(
            "createDistributable", "createReleaseDistributable",
            "packageDistributionForCurrentOS", "packageReleaseDistributionForCurrentOS",
            "packageMsi", "packageDeb", "packageRpm", "packageDmg", "packagePkg",
            "packageReleaseMsi", "packageReleaseDeb", "packageReleaseRpm", "packageReleaseDmg", "packageReleasePkg",
        )
    ) {
        dependsOn(stageServiceBinary)
    }
    // prepareAppResources copies the resources tree into the image, so the service binary has to
    // be staged before it runs, not after.
    if (name == "prepareAppResources") {
        dependsOn(stageServiceBinary)
        if (isUnixHost) {
            doLast {
                outputs.files.asFileTree
                    .matching { include("**/service/yumi-service") }
                    .forEach { ensureExecutableUnix(it) }
            }
        }
    }
}
// Compose 1.11.1's AbstractJPackageTask.prepareWorkingDir copies appResourcesDir into its staging
// directory via Kotlin File.copyTo(), stripping POSIX +x bits (0755 -> 0644) before jpackage runs.
// Restore 0755 on the created app-image immediately after createDistributable (and re-sign Yumi.app
// on macOS before packageDmg/packagePkg consume it via --app-image). On Linux, also feed that fixed
// app-image into packageDeb/packageRpm so .deb and .rpm preserve 0755 on yumi-service.
if (isUnixHost) {
    tasks.withType<AbstractJPackageTask>().configureEach {
        if (name == "createDistributable" || name == "createReleaseDistributable") {
            doLast {
                val dest = destinationDir.get().asFile
                val serviceBinaries = dest.walkTopDown()
                    .filter { it.isFile && it.name == "yumi-service" }
                    .toList()
                check(serviceBinaries.isNotEmpty()) {
                    "Expected bundled yumi-service inside ${dest.absolutePath}"
                }
                serviceBinaries.forEach { ensureExecutableUnix(it) }
                if (isMacHost) {
                    val appBundle = dest.listFiles()?.firstOrNull { it.isDirectory && it.name.endsWith(".app") }
                        ?: error("Expected .app bundle inside ${dest.absolutePath}")
                    val sign = ProcessBuilder("codesign", "--force", "--deep", "--sign", "-", appBundle.absolutePath)
                        .redirectErrorStream(true)
                        .start()
                    val signOut = sign.inputStream.bufferedReader().use { it.readText() }
                    check(sign.waitFor() == 0) {
                        "codesign failed for ${appBundle.absolutePath}: $signOut"
                    }
                }
            }
        } else if (isLinuxHost && name in setOf("packageDeb", "packageRpm", "packageReleaseDeb", "packageReleaseRpm")) {
            val distName = if (name.startsWith("packageRelease")) "createReleaseDistributable" else "createDistributable"
            val distTask = tasks.named<AbstractJPackageTask>(distName)
            dependsOn(distTask)
            appImage.set(distTask.flatMap { it.destinationDir.dir("Yumi") })
        }
    }
}

compose.desktop {
    application {
        mainClass = "com.yumi.desktop.MainKt"
        nativeDistributions {
            // One format per platform: Msi for Windows (wrapped by the Inno installer), deb and
            // rpm for Linux, Dmg to hand someone and Pkg for the updater to install on macOS.
            targetFormats(TargetFormat.Msi, TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Dmg, TargetFormat.Pkg)
            packageName = "Yumi"
            packageVersion = releaseVersion
            modules(
                "java.desktop",
                "java.instrument",
                "java.logging",
                "java.management",
                "java.net.http",
                "jdk.charsets",
                "jdk.crypto.ec",
                "jdk.localedata",
                "jdk.management",
                "jdk.unsupported",
            )
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
            windows { menu = true; shortcut = true; upgradeUuid = "e8cb03d0-c852-4375-bf1b-a83f09e118b7"
                iconFile.set(project.file("icon/yumi.ico")) }
            linux {
                iconFile.set(project.file("icon/yumi-256.png"))
                debMaintainer = "yumi-desktop@users.noreply.github.com"
            }
            macOS {
                iconFile.set(project.file("icon/yumi.icns"))
                bundleID = "app.yumi.desktop"
                dockName = "Yumi"
            }
        }
    }
}
