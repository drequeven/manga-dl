plugins {
    kotlin("jvm") version "2.2.10"
    application
}

group = "local.mangadl"
version = "1.0.0"

repositories {
    mavenCentral()
    google()
    maven("https://jitpack.io")
}

dependencies {
    implementation("org.xerial:sqlite-jdbc:3.49.1.0")
    testImplementation("junit:junit:4.13.2")
    implementation("com.github.clquwu:kotatsu-parsers-redo:22e1c623c9") {
        exclude(group = "org.json", module = "json")
    }
    implementation("org.json:json:20240303")
    implementation("org.jsoup:jsoup:1.21.2")
    implementation("com.squareup.okhttp3:okhttp:5.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.sejda.imageio:webp-imageio:0.1.6")
}

application {
    mainClass.set("local.mangadl.MainKt")
    // Limite do heap para o catálogo e o bot. MANGA_DL_OPTS pode ajustar o teto.
    applicationDefaultJvmArgs = listOf("-Xms32m", "-Xmx384m", "-XX:+UseSerialGC")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        freeCompilerArgs.add("-opt-in=org.koitharu.kotatsu.parsers.InternalParsersApi")
    }
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}

// The installed distribution is self-contained apart from Java. No Go runtime
// is needed on the machine running the bot.
val nativeOS = when {
    System.getProperty("os.name").startsWith("Windows") -> "windows"
    System.getProperty("os.name").startsWith("Mac") -> "darwin"
    else -> "linux"
}
val nativeArch = when (System.getProperty("os.arch")) {
    "amd64", "x86_64" -> "amd64"
    "arm64", "aarch64" -> "arm64"
    else -> "unsupported"
}
val goTool = System.getenv("PATH").orEmpty().split(File.pathSeparator)
    .map { File(it, if (nativeOS == "windows") "go.exe" else "go") }
    .firstOrNull { it.isFile && it.canExecute() }
val useGo = goTool != null && !providers.gradleProperty("noGo").isPresent && nativeArch != "unsupported"
val workerFiles = fileTree("worker") { include("*.go", "go.mod") }
fun workerFile(os: String, arch: String) =
    layout.buildDirectory.file("worker/manga-pages-$os-$arch" + if (os == "windows") ".exe" else "").get().asFile

fun compileWorker(os: String, arch: String): TaskProvider<Exec> {
    val binary = workerFile(os, arch)
    return tasks.register<Exec>("goPages_${os}_$arch") {
        inputs.files(workerFiles)
        outputs.file(binary)
        workingDir("worker")
        environment("GOOS", os)
        environment("GOARCH", arch)
        environment("CGO_ENABLED", "0")
        environment("GOTOOLCHAIN", "local")
        commandLine(goTool ?: "go", "build", "-trimpath", "-buildvcs=false",
            "-ldflags=-s -w", "-o", binary.absolutePath, ".")
    }
}

tasks.named<Test>("test") {
    // Isolate warnings from fallback tests and keep temporary state out of the live catalog.
    val sandbox = layout.buildDirectory.dir("test-runtime").get().asFile
    workingDir(sandbox)
    doFirst { sandbox.mkdirs() }
}

distributions.named("main") {
    contents { from("iniciar-receptor.bat", "iniciar-catalogo.bat", "iniciar-mobile.bat", "conectar-mobile.bat", "README.md", "MTProto.md", "INDEX.md", "SKYLOCKER.md") }
}

// Shareable distribution and separate opt-in private migration snapshot.
val vmBin = "manga-dl/build/install/manga-dl/bin"
fun registerVmPackage(taskName: String, filename: String, withState: Boolean) = tasks.register<Tar>(taskName) {
    description = if (withState) "Pacote privado com o estado local do bot" else "Pacote Linux sem dados pessoais"
    archiveFileName.set(filename)
    destinationDirectory.set(layout.buildDirectory)
    compression = Compression.GZIP
    from(tasks.named("startScripts")) {
        include("manga-dl")
        into(vmBin)
        filePermissions { unix("755") }
    }
    into("manga-dl/build/install/manga-dl/lib") {
        from(tasks.named("jar"))
        from(configurations.runtimeClasspath)
    }
    from("deploy/vm") {
        include("LEIA-ME.md", "instalar-vm.sh")
        into("manga-dl/deploy/vm")
    }
    from(listOf("MTProto.md", "INDEX.md", "SKYLOCKER.md")) { into("manga-dl") }
    if (withState) from("telegram-data") {
        include("backup-futon.json", "fontes.txt", "state.json", "rate.json")
        into("manga-dl/telegram-data")
        filePermissions { unix("600") }
    }
}

val vmPackage = registerVmPackage("vmPackage", "manga-dl-vm.tar.gz", true)
val vmPortable = registerVmPackage("vmPortable", "manga-dl-vm-portable.tar.gz", false)

if (useGo) {
    val localWorker = compileWorker(nativeOS, nativeArch)
    val localBinary = workerFile(nativeOS, nativeArch)
    distributions.named("main") {
        contents {
            from(localWorker) {
                into("bin")
                filePermissions { unix("755") }
            }
        }
    }
    tasks.named<JavaExec>("run") {
        dependsOn(localWorker)
        systemProperty("mangadl.worker", localBinary.absolutePath)
    }
    val goTest = tasks.register<Exec>("testGo") {
        workingDir("worker")
        environment("CGO_ENABLED", "0")
        environment("GOTOOLCHAIN", "local")
        commandLine(goTool!!, "test", "./...")
    }
    tasks.named<Test>("test") {
        dependsOn(localWorker, goTest)
        environment("MANGA_DL_GO_CBZ", "1")
        systemProperty("mangadl.worker", localBinary.absolutePath)
    }
    val linuxWorkers = listOf("amd64", "arm64").map { arch ->
        if (nativeOS == "linux" && nativeArch == arch) localWorker else compileWorker("linux", arch)
    }
    tasks.register("vmWorkers") { dependsOn(linuxWorkers) }
    listOf(vmPackage, vmPortable).forEach { pkg ->
        pkg.configure {
            from(linuxWorkers) {
                into(vmBin)
                filePermissions { unix("755") }
            }
        }
    }
} else {
    logger.lifecycle("manga-dl: usando apenas Kotlin (sem Go ou -PnoGo).")
}
