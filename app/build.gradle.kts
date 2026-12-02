import javax.imageio.ImageIO
import java.io.File
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

/** Builds the two native-island icons from each original transparent pair, without resampling. */
@CacheableTask
abstract class GenerateIslandEarbuds : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceImages: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val output = outputDirectory.get().dir("drawable-nodpi").asFile
        check(output.isDirectory || output.mkdirs()) { "Cannot create the island artwork directory" }
        for (file in sourceImages.files.sortedBy { it.name }) {
            val product = file.name.removeSuffix("_pair.png")
            val source = checkNotNull(ImageIO.read(file)) { "Cannot read ${file.name}" }
            check(source.colorModel.hasAlpha()) { "${file.name} must have transparency" }
            val middle = source.width / 2
            check((0 until source.height).all { (source.getRGB(middle, it) ushr 24) == 0 }) {
                "${file.name} needs a transparent gap between the two earbuds"
            }
            for ((side, columns) in listOf("left" to (0 until middle), "right" to (middle until source.width))) {
                val visibleColumns = columns.filter { x ->
                    (0 until source.height).any { y -> (source.getRGB(x, y) ushr 24) != 0 }
                }
                check(visibleColumns.isNotEmpty()) { "The $side earbud is missing from ${file.name}" }
                val first = visibleColumns.first()
                val width = visibleColumns.last() - first + 1
                val earbud = source.getSubimage(first, 0, width, source.height)
                check(ImageIO.write(earbud, "png", output.resolve("${product}_$side.png"))) {
                    "Cannot write the $product $side island artwork"
                }
                logger.lifecycle("Island $product $side earbud: x=$first, width=$width, height=${source.height}")
            }
        }
    }
}

val generateIslandEarbuds = tasks.register<GenerateIslandEarbuds>("generateIslandEarbuds") {
    sourceImages.from(fileTree("src/main/res/drawable-nodpi") { include("*_pair.png") })
    outputDirectory.set(layout.buildDirectory.dir("generated/res/island-earbuds"))
}

androidComponents.onVariants { variant ->
    variant.sources.res?.addGeneratedSourceDirectory(generateIslandEarbuds, GenerateIslandEarbuds::outputDirectory)
}

android {
    namespace = "com.hyper.podsrx"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"
    ndkVersion = "27.1.12297006"
    defaultConfig {
        applicationId = "com.hyper.podsrx"
        minSdk = 36
        targetSdk = 37
        versionCode = 62
        versionName = "1.0.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures { compose = true; buildConfig = true }
    providers.environmentVariable("HYPERPODS_TEST_KEYSTORE").orNull?.let { path ->
        signingConfigs.getByName("debug") {
            storeFile = file(path)
        }
    }
    buildTypes {
        release { isMinifyEnabled = true; isShrinkResources = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") }
        create("deviceTest") {
            initWith(getByName("release"))
            signingConfig=signingConfigs.getByName("debug")
            matchingFallbacks+=listOf("release")
            if (defaultConfig.versionName?.endsWith("-dev") == true) {
                versionNameSuffix = "-device-test"
            }
        }
    }
    packaging { resources.merges += setOf("META-INF/LICENSE*", "META-INF/NOTICE*") }
    androidResources {
        noCompress += listOf("ttf", "otf")
        generateLocaleConfig = true
    }
    dependenciesInfo { includeInApk = false; includeInBundle = false }
}
dependencies {
    implementation(project(":core:protocol"))
    implementation(project(":core:wire"))
    implementation(project(":hook"))
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.foundation:foundation:1.12.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("io.github.neoruaa.glasmio:glasmio-scaffold:0.1.0")
    implementation("io.github.neoruaa.glasmio:glasmio-preference:0.1.0")
    val miuixVersion = "0.9.5-593e74a4-SNAPSHOT"
    implementation("top.yukonga.miuix.kmp:miuix-ui:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-preference:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-blur:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-glass:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-nav:$miuixVersion")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
}

/** Host-owned fonts are copied only into generated APK assets. */
abstract class GenerateHyperPodsFontAssets : DefaultTask() {
    @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceFont: RegularFileProperty
    @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceItalicFont: RegularFileProperty
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun generate() {
        val output = outputDirectory.get().asFile
        check(output.isDirectory || output.mkdirs()) { "Cannot create font output directory" }
        for (name in listOf("sf_pro.ttf", "sf_pro_italic.ttf")) {
            val previous = output.resolve(name)
            check(!previous.exists() || previous.delete()) { "Cannot replace generated font $name" }
        }
        fun copy(source: RegularFileProperty, name: String) {
            source.orNull?.asFile?.let { font ->
                val signature = font.inputStream().use { it.readNBytes(4).toList() }
                require(signature in listOf(
                    listOf<Byte>(0, 1, 0, 0), "OTTO".toByteArray().toList(),
                    "ttcf".toByteArray().toList(), "true".toByteArray().toList()
                )) { "$name must be an OpenType or TrueType font." }
                font.copyTo(output.resolve(name), overwrite = true)
            }
        }
        copy(sourceFont, "sf_pro.ttf")
        copy(sourceItalicFont, "sf_pro_italic.ttf")
    }
}

val fontProperties = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties"))
    .asText.orElse("").map { contents -> Properties().apply { load(contents.reader()) } }
val regularFontPath = providers.gradleProperty("glasmio.symbolFont")
    .orElse(providers.environmentVariable("HYPERPODS_SF_PRO"))
    .orElse(fontProperties.map { it.getProperty("glasmio.symbolFont", "") })
    .map { it.trim() }.filter { it.isNotEmpty() }
val italicFontPath = providers.gradleProperty("glasmio.italicFont")
    .orElse(providers.environmentVariable("HYPERPODS_SF_PRO_ITALIC"))
    .orElse(fontProperties.map { it.getProperty("glasmio.italicFont", "") })
    .map { it.trim() }.filter { it.isNotEmpty() }
val generateHyperPodsFontAssets = tasks.register<GenerateHyperPodsFontAssets>("generateHyperPodsFontAssets") {
    sourceFont.set(layout.file(regularFontPath.map { File(it) }))
    sourceItalicFont.set(layout.file(italicFontPath.map { File(it) }))
    outputDirectory.set(layout.buildDirectory.dir("generated/hyperpods-fonts/assets"))
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(generateHyperPodsFontAssets, GenerateHyperPodsFontAssets::outputDirectory)
}
