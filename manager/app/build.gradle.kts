@file:Suppress("UnstableApiUsage")

import com.android.build.api.artifact.ScopedArtifact
import com.android.build.api.variant.ScopedArtifacts
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.gradle.api.DefaultTask
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.jf.dexlib2.DexFileFactory
import org.jf.dexlib2.iface.DexFile
import org.jf.dexlib2.immutable.ImmutableClassDef
import org.jf.dexlib2.immutable.ImmutableMethod
import org.jf.dexlib2.immutable.ImmutableMethodImplementation
import org.jf.dexlib2.writer.pool.DexPool

plugins {
    alias(libs.plugins.agp.app)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.lsplugin.apksign)
    id("kotlin-parcelize")
}

val androidCompileSdkVersion = rootProject.extra["androidCompileSdkVersion"] as Int
val androidCompileSdkVersionMinor = rootProject.extra["androidCompileSdkVersionMinor"] as Int
val androidCompileNdkVersion = rootProject.extra["androidCompileNdkVersion"] as String
val androidBuildToolsVersion = rootProject.extra["androidBuildToolsVersion"] as String
val androidMinSdkVersion = rootProject.extra["androidMinSdkVersion"] as Int
val androidTargetSdkVersion = rootProject.extra["androidTargetSdkVersion"] as Int
val androidSourceCompatibility = rootProject.extra["androidSourceCompatibility"] as JavaVersion
val androidTargetCompatibility = rootProject.extra["androidTargetCompatibility"] as JavaVersion
val managerVersionCode = rootProject.extra["managerVersionCode"] as Int
val managerVersionName = rootProject.extra["managerVersionName"] as String

val isPrBuild = project.findProperty("IS_PR_BUILD")?.toString()?.toBoolean() ?: false
val managerPackageName = "m.s"
val managerName = project.findProperty("KSU_NAME")?.toString() ?: if (isPrBuild) "KernelSU PR" else "KernelSU"

apksign {
    storeFileProperty = "KEYSTORE_FILE"
    storePasswordProperty = "KEYSTORE_PASSWORD"
    keyAliasProperty = "KEY_ALIAS"
    keyPasswordProperty = "KEY_PASSWORD"
}

val baseCFlags = listOf(
    "-Wall", "-Qunused-arguments", "-fvisibility=hidden", "-fvisibility-inlines-hidden",
    "-fno-exceptions", "-fno-stack-protector", "-fomit-frame-pointer",
    "-Wno-builtin-macro-redefined", "-Wno-unused-value", "-D__FILE__=__FILE_NAME__"
)
val baseCppFlags = baseCFlags + "-fno-rtti"

android {
    namespace = "me.weishu.kernelsu"

    buildTypes {
        debug {
            externalNativeBuild {
                cmake {
                    arguments += listOf("-DCMAKE_CXX_FLAGS_DEBUG=-Og", "-DCMAKE_C_FLAGS_DEBUG=-Og")
                }
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo.include = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            externalNativeBuild {
                cmake {
                    arguments += "-DDEBUG_SYMBOLS_PATH=${layout.buildDirectory.get().asFile.absolutePath}/symbols"
                    arguments += "-DCMAKE_BUILD_TYPE=Release"

                    val releaseFlags = listOf(
                        "-flto", "-ffunction-sections", "-fdata-sections", "-Wl,--gc-sections",
                        "-fno-unwind-tables", "-fno-asynchronous-unwind-tables", "-Wl,--exclude-libs,ALL"
                    )
                    val configFlags = listOf("-Oz", "-DNDEBUG").joinToString(" ")

                    cppFlags += releaseFlags
                    cFlags += releaseFlags

                    arguments += listOf(
                        "-DCMAKE_CXX_FLAGS_RELEASE=$configFlags",
                        "-DCMAKE_C_FLAGS_RELEASE=$configFlags",
                        "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,--icf=all -s -Wl,--hash-style=sysv -Wl,-z,norelro"
                    )
                }
            }
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        resValues = true
        compose = true
        prefab = true
    }

    packaging {
        dex {
            useLegacyPackaging = true
        }
        jniLibs {
            useLegacyPackaging = true
            excludes += "lib/*/libandroidx.graphics.path.so"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    androidResources {
        generateLocaleConfig = true
    }
    compileSdk {
        version =
            release(androidCompileSdkVersion) {
                minorApiLevel = androidCompileSdkVersionMinor
            }
    }
    buildToolsVersion = androidBuildToolsVersion
    ndkVersion = androidCompileNdkVersion

    defaultConfig {
        minSdk = androidMinSdkVersion
        targetSdk = androidTargetSdkVersion
        versionCode = managerVersionCode
        versionName = managerVersionName
        applicationId = managerPackageName
        multiDexEnabled = false
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("boolean", "IS_PR_BUILD", isPrBuild.toString())
        resValue("string", "app_name", managerName)

        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=none"
                cFlags += baseCFlags + "-std=c2x"
                cppFlags += baseCppFlags + "-std=c++2b"
            }
        }

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = androidSourceCompatibility
        targetCompatibility = androidTargetCompatibility
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.packaging.resources.excludes.addAll(listOf("kotlin/**", "**.bin"))

        val stripClasses = tasks.register<StripDebugInfoTask>("strip${variant.name.replaceFirstChar { it.uppercase() }}DebugInfo")
        variant.artifacts.forScope(ScopedArtifacts.Scope.PROJECT)
            .use(stripClasses)
            .toTransform(
                ScopedArtifact.CLASSES,
                StripDebugInfoTask::allJars,
                StripDebugInfoTask::allDirectories,
                StripDebugInfoTask::output,
            )

        val capName = variant.name.replaceFirstChar { it.uppercase() }
        val stripDex = tasks.register<StripDexDebugInfoTask>("strip${capName}DexDebugInfo") {
            dexDir.set(layout.buildDirectory.dir("intermediates/dex/${variant.name}"))
        }
        val minifyTaskName = "minify${capName}WithR8"
        tasks.matching { it.name == minifyTaskName }.configureEach {
            finalizedBy(stripDex)
        }
        tasks.matching { it.name == "package${capName}" }.configureEach {
            dependsOn(stripDex)
        }
        stripDex.configure {
            mustRunAfter(minifyTaskName)
        }
    }
}

base {
    archivesName.set(
        "${managerName.replace(" ", "_")}_${managerVersionName}_${managerVersionCode}"
    )
}

dependencies {
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)

    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.concurrent.futures)

    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigationevent.compose)

    implementation(libs.com.github.topjohnwu.libsu.core)
    implementation(libs.com.github.topjohnwu.libsu.service)
    implementation(libs.com.github.topjohnwu.libsu.io)

    implementation(libs.dev.rikka.rikkax.parcelablelist)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.gfm.strikethrough)
    implementation(libs.commonmark.ext.autolink)
    implementation(libs.commonmark.ext.task.list.items)
    implementation(libs.syntaxmp.tokenizer)
    implementation(libs.jsoup)

    implementation(libs.androidx.webkit)

    implementation(libs.lsposed.cxx)

    implementation(libs.hiddenapibypass)

    implementation(libs.miuix.ui)
    implementation(libs.miuix.icons.symbol)
    implementation(libs.miuix.nav)
    implementation(libs.miuix.preference)
    implementation(libs.miuix.blur)
    implementation(libs.miuix.glass)

    implementation(platform(libs.okhttp.bom))
    implementation(libs.okhttp)

    implementation(libs.material.color.utilities)

    implementation(libs.appiconloader)

    implementation(libs.commons.compress)

    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.runner)
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
        )
    }
}


abstract class StripDebugInfoTask : DefaultTask() {
    @get:InputFiles
    abstract val allJars: ListProperty<RegularFile>

    @get:InputFiles
    abstract val allDirectories: ListProperty<Directory>

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun taskAction() {
        val outFile = output.get().asFile
        outFile.parentFile?.mkdirs()
        val written = HashSet<String>()
        JarOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { jarOut ->
            fun put(name: String, bytes: ByteArray) {
                if (!written.add(name)) return
                val entry = ZipEntry(name)
                entry.time = 0L
                jarOut.putNextEntry(entry)
                jarOut.write(bytes)
                jarOut.closeEntry()
            }
            for (jarFile in allJars.get().map { it.asFile }) {
                if (!jarFile.isFile) continue
                JarFile(jarFile).use { jar ->
                    for (entry in jar.entries()) {
                        if (entry.isDirectory) continue
                        val bytes = jar.getInputStream(entry).use { it.readBytes() }
                        if (entry.name.endsWith(".class")) {
                            put(entry.name, stripClass(bytes))
                        } else {
                            put(entry.name, bytes)
                        }
                    }
                }
            }
            for (dir in allDirectories.get().map { it.asFile }) {
                if (!dir.isDirectory) continue
                dir.walkTopDown().filter { it.isFile }.forEach { file ->
                    val name = file.relativeTo(dir).invariantSeparatorsPath
                    val bytes = file.readBytes()
                    if (name.endsWith(".class")) put(name, stripClass(bytes)) else put(name, bytes)
                }
            }
        }
    }

    private fun stripClass(bytes: ByteArray): ByteArray {
        val reader = ClassReader(bytes)
        val writer = ClassWriter(reader, 0)
        val visitor = object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?
            ): MethodVisitor? {
                val mv = super.visitMethod(access, name, descriptor, signature, exceptions) ?: return null
                return object : MethodVisitor(Opcodes.ASM9, mv) {
                    override fun visitParameter(name: String?, access: Int) {
                        // Drop parameter names so no MethodParameters attribute is emitted.
                    }
                }
            }
        }
        reader.accept(visitor, ClassReader.SKIP_DEBUG)
        return writer.toByteArray()
    }
}

abstract class StripDexDebugInfoTask : DefaultTask() {
    @get:Internal
    abstract val dexDir: DirectoryProperty

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun taskAction() {
        val configured = dexDir.get().asFile
        val dir = if (configured.isDirectory) configured else configured.parentFile?.walkTopDown()
            ?.filter { it.isDirectory && it.name.startsWith("minify") && it.name.endsWith("WithR8") }
            ?.toList()?.singleOrNull() ?: return
        val dexFiles = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".dex") }.toList()
        for (file in dexFiles) {
            val input = DexFileFactory.loadDexFile(file, null)
            val classes = input.classes.mapTo(LinkedHashSet()) { classDef ->
                ImmutableClassDef(
                    classDef.type,
                    classDef.accessFlags,
                    classDef.superclass,
                    classDef.interfaces,
                    null,
                    classDef.annotations,
                    classDef.staticFields,
                    classDef.instanceFields,
                    classDef.directMethods.map { stripMethod(it) },
                    classDef.virtualMethods.map { stripMethod(it) },
                )
            }
            val stripped = object : DexFile {
                override fun getClasses() = classes
                override fun getOpcodes() = input.opcodes
            }
            val tmp = File(file.parentFile, file.name + ".tmp")
            DexPool.writeTo(tmp.absolutePath, stripped)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun stripMethod(method: org.jf.dexlib2.iface.Method): ImmutableMethod {
        val impl = method.implementation
        val strippedImpl = if (impl == null) null else ImmutableMethodImplementation(
            impl.registerCount,
            impl.instructions,
            impl.tryBlocks,
            emptyList(),
        )
        return ImmutableMethod(
            method.definingClass,
            method.name,
            method.parameters,
            method.returnType,
            method.accessFlags,
            method.annotations.filterNot { it.type == "Ldalvik/annotation/MethodParameters;" }.toSet(),
            method.hiddenApiRestrictions,
            strippedImpl,
        )
    }
}
