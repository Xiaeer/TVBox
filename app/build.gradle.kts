import com.android.build.api.artifact.SingleArtifact
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

check(!file("src/main/assets/default_source.json").exists()) {
    "请将自用点播规则移到 local/sources/default_source.json，防止打入公开版。"
}
val personalSource = rootProject.file("local/sources/default_source.json")

// 仅复制指定文件，避免将 local 目录中的其他私有数据打包。
abstract class PreparePersonalAssets : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceFile: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copyRule() {
        val source = sourceFile.get().asFile
        require(source.length() <= 2L * 1024 * 1024 && source.readText().length <= 512 * 1024) {
            "自用规则超过 524288 个字符，请精简后重新构建"
        }
        source.copyTo(outputDir.file("default_source.json").get().asFile, overwrite = true)
    }
}

// 放行的家庭服务地址只生成到 personal 的网络安全配置中。
abstract class PreparePersonalNetworkConfig : DefaultTask() {
    @get:Input
    abstract val hosts: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val addresses = hosts.get().lineSequence()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        val xml = buildString {
            appendLine("<network-security-config>")
            appendLine("""    <base-config cleartextTrafficPermitted="false" />""")
            if (addresses.isNotEmpty()) {
                appendLine("""    <domain-config cleartextTrafficPermitted="true">""")
                addresses.forEach { address ->
                    val parts = address.split('.').map { it.toIntOrNull() ?: -1 }
                    require(parts.size == 4 && parts.all { it in 0..255 } &&
                        parts.joinToString(".") == address &&
                        (parts[0] == 10 || parts[0] == 172 && parts[1] in 16..31 ||
                            parts[0] == 192 && parts[1] == 168)
                    ) { "local/http-hosts.txt 每行只允许一个局域网 IPv4 地址" }
                    appendLine("""        <domain includeSubdomains="false">$address</domain>""")
                }
                appendLine("    </domain-config>")
            }
            appendLine("</network-security-config>")
        }
        val output = outputDir.file("xml/network_security_config.xml").get().asFile
        output.parentFile.mkdirs()
        output.writeText(xml)
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("personal")) { variant ->
    val hostsFile = rootProject.layout.projectDirectory.file("local/http-hosts.txt")
    val prepareNetwork = tasks.register<PreparePersonalNetworkConfig>("preparePersonalNetworkConfig") {
        hosts.set(providers.fileContents(hostsFile).asText.orElse(""))
    }
    variant.sources.res?.addGeneratedSourceDirectory(prepareNetwork, PreparePersonalNetworkConfig::outputDir)

    val prepareAssets = tasks.register<PreparePersonalAssets>("preparePersonalAssets") {
        sourceFile.set(personalSource)
    }
    variant.sources.assets?.addGeneratedSourceDirectory(prepareAssets, PreparePersonalAssets::outputDir)

    // 仅给本机的 Personal 部署任务提供 SDK 和产物。构建 APK 本身不依赖设备。
    val localInstaller = rootProject.file("local/tv-install.gradle.kts")
    if (localInstaller.isFile) {
        extra["personalAdb"] = androidComponents.sdkComponents.adb
        extra["personalApks"] = variant.artifacts.get(SingleArtifact.APK)
        apply(from = localInstaller)
    }
}

android {
    namespace = "com.xiaeer.tvbox"
    compileSdk = 37

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.xiaeer.tvbox"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }

        if (personalSource.isFile) {
            create("personal") {
                initWith(getByName("release"))
                isDebuggable = false
                // 保留已有自用安装的签名和包名，避免升级需要卸载和清除数据。
                signingConfig = signingConfigs.getByName("debug")
                matchingFallbacks += "release"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

ksp {
    arg("room.schemaLocation", file("schemas").absolutePath)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.viewpager2)

    // Room Database
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)

    // ExoPlayer (Media3)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.exoplayer.hls)

    // Coroutines
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    // Leanback (TV Support)
    implementation(libs.androidx.leanback.grid)

    // Lifecycle
    implementation(libs.androidx.lifecycle.runtime)

    // Serialization
    implementation(libs.kotlinx.serialization.json)

    // Media3 间接依赖 Guava，限制到已修复的 Android 版本。
    constraints {
        implementation(libs.guava) {
            because("CVE-2026-102554")
        }
    }

    // Network
    implementation(libs.okhttp)

    // Image Loading (Coil 3.x)
    implementation(libs.coil)
    implementation(libs.coil.network.okhttp)
    // Palette (提取图片主色调)
    implementation(libs.androidx.palette)

    // QuickJS 纯计算沙箱（Android 自动解析 android AAR，JVM 单测引入 jvm 变体）
    implementation(libs.quickjs.kt)

    testImplementation(libs.junit)
    testImplementation(libs.quickjs.kt.jvm)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
