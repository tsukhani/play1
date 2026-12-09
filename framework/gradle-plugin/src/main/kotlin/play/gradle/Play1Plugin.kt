package play.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logger
import org.gradle.api.logging.Logging
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.kotlin.dsl.create
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import org.gradle.process.ProcessForkOptions
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject

abstract class Play1Extension {
    abstract val frameworkPath: DirectoryProperty
    abstract val frameworkVersion: Property<String>
    abstract val modules: ListProperty<String>

    /**
     * PF-192: libraries, as "group:artifact", that the application keeps at its own version.
     * Every other library the fork ships in framework/lib is excluded from the application's
     * resolved dependencies; for these the fork's jar is left out instead.
     */
    abstract val appManagedLibraries: ListProperty<String>

    /**
     * PF-194: fail the build, rather than only warn, when one of the application's dependencies
     * asks for a newer version of a library framework/lib ships. -PfailOnNewerLibraryRequests
     * overrides it for one build.
     */
    abstract val failOnNewerLibraryRequests: Property<Boolean>

    /**
     * PF-193: import the BOM of each library family framework/lib ships, at the version it ships,
     * so that a member of the family declared without a version resolves at the fork's version.
     */
    abstract val importFrameworkBoms: Property<Boolean>

    /**
     * PF-230: how many JVMs Gradle's test task runs the application's tests in, each a test-mode
     * application of its own that runs its classes one at a time. -PtestJvms overrides it for
     * one build. [DEFAULT_TEST_JVMS] unless set.
     */
    abstract val testJvms: Property<Int>

    fun modules(vararg names: String) {
        modules.addAll(*names)
    }

    fun appManagedLibraries(vararg modules: String) {
        appManagedLibraries.addAll(*modules)
    }
}

class Play1Plugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.pluginManager.apply("java")

        val ext = project.extensions.create<Play1Extension>("play1").apply {
            frameworkVersion.convention("1.13.0-SNAPSHOT")
            modules.convention(emptyList())
            appManagedLibraries.convention(emptyList())
            failOnNewerLibraryRequests.convention(false)
            importFrameworkBoms.convention(false)
            testJvms.convention(DEFAULT_TEST_JVMS)
        }
        // play.id and http.port are NOT exposed as DSL properties. Configure them in
        // conf/application.conf (or %prefix.* overrides). Override at task time via
        // -PplayId=staging or -PhttpPort=8080. The plugin reads these gradle
        // properties directly inside each task that needs them.

        project.configurations.create("playFramework").apply {
            isCanBeConsumed = false
            isCanBeResolved = true
            description = "The Play 1 framework jar"
        }

        val playModule = project.configurations.create("playModule").apply {
            isCanBeConsumed = false
            isCanBeResolved = true
            description = "Play 1 modules (zip artifacts)"
        }

        configureSourceSets(project, ext)
        configurePreview(project)
        configureTestTask(project, ext)
        // After the build script, which sets frameworkPath and appManagedLibraries.
        project.afterEvaluate { alignWithFrameworkLib(project, ext) }

        // compileJava/compileTestJava read modules/*/lib/*.jar via the source set
        // compileClasspath we configured above. They need extractPlayModules to have
        // populated modules/ before they run, otherwise Gradle 9+ flags an
        // implicit-dependency error.
        project.tasks.matching { it.name == "compileJava" || it.name == "compileTestJava" }
            .configureEach { dependsOn("extractPlayModules") }

        // Fail loudly when the configured frameworkVersion does not resolve to a
        // real jar in $frameworkPath/framework/. Without this check, project.files()
        // silently drops missing paths from the compile classpath, producing an
        // unhelpful wall of "package play does not exist" errors at javac time.
        // Wired in as a dependency of extractPlayModules below, so every
        // framework-consuming task (compileJava, playRun, playTest, playPrecompile,
        // playBundle, ...) inherits it transitively.
        project.tasks.register("_playValidateFramework") {
            val jarProvider = ext.frameworkPath.file(ext.frameworkVersion.map { "framework/play-$it.jar" })
            val versionProvider = ext.frameworkVersion
            val frameworkDirProvider = ext.frameworkPath.dir("framework")
            doLast {
                val jar = jarProvider.get().asFile
                if (jar.exists()) return@doLast
                val frameworkDir = frameworkDirProvider.get().asFile
                val available = frameworkDir.listFiles { _, name -> name.matches(Regex("play-.*\\.jar")) }
                    ?.map { it.name }?.sorted() ?: emptyList()
                throw GradleException(buildString {
                    appendLine("Play framework jar not found: ${jar.absolutePath}")
                    appendLine("  Configured frameworkVersion = '${versionProvider.get()}'")
                    if (available.isEmpty()) {
                        appendLine("  No play-*.jar files exist in $frameworkDir.")
                        appendLine("  Check that play1 { frameworkPath } points to a built Play 1 distribution.")
                    } else {
                        appendLine("  Available jars: ${available.joinToString(", ")}")
                        appendLine("  Set play1 { frameworkVersion } in build.gradle.kts to match an available jar.")
                    }
                })
            }
        }

        project.tasks.register<ExtractPlayModulesTask>("extractPlayModules") {
            group = "play1"
            description = "Populate modules/<name>/ from framework-bundled and Ivy-resolved sources"
            dependsOn("_playValidateFramework")
            moduleZips.from(playModule)
            frameworkModules.from(project.provider {
                val modulesRoot = ext.frameworkPath.dir("modules").get().asFile
                ext.modules.get().mapNotNull { name ->
                    val candidate = File(modulesRoot, name)
                    if (candidate.isDirectory) candidate else null
                }
            })
            outputDir.set(project.layout.projectDirectory.dir("modules"))
        }

        registerPlayJvmTask(project, ext, "playRun",
            description = "Run the Play application in development mode",
            playIdOverride = null,
            extraSysprops = emptyList(),
            includeHttpPort = true,
            startsApplication = true)

        registerPlayJvmTask(project, ext, "playTest",
            description = "Run the Play application in test mode (auto-mounts the testrunner module)",
            playIdOverride = "test",
            extraSysprops = emptyList(),
            includeHttpPort = true)

        project.tasks.register<Delete>("playPrecompileClean") {
            delete(
                project.layout.projectDirectory.dir("tmp"),
                project.layout.projectDirectory.dir("precompiled")
            )
        }

        registerPlayJvmTask(project, ext, "playPrecompile",
            description = "Precompile all Java sources and templates into precompiled/",
            playIdOverride = "test",
            extraSysprops = listOf("-Dprecompile=yes"),
            includeHttpPort = false,
            extraDependsOn = listOf("playPrecompileClean"),
            // Precompile spawns a JVM only to walk classes/templates and write
            // bytecode + parsed templates to precompiled/ — no application code
            // runs. Skip the conf-driven javaagent / agentlib / JMX flags that
            // playId="test" would otherwise drag in (the typical example is
            // %test.javaagent.path=bin/jacocoagent.jar, intended for play
            // autotest's coverage instrumentation but useless here, and a hard
            // VM-init failure when the agent jar isn't on disk).
            inheritInstrumentation = false)

        // Not part of playDist or playBundle, which pack the jar themselves as they build
        // the artifact. This is for a build that wants the classes as one jar before that,
        // as the input of a step that rewrites them; see precompiledJar on those two tasks.
        project.tasks.register<PlayPrecompiledJarTask>("playPrecompiledJar") {
            group = "play1"
            description = "Pack the classes under precompiled/java into build/play/precompiled/classes.jar, the form playDist and playBundle ship them in"
            dependsOn("playPrecompile")
            projectDir.set(project.layout.projectDirectory)
            jar.set(project.layout.buildDirectory.file("play/precompiled/classes.jar"))
            outputs.upToDateWhen { false }
        }

        // PF-169: shared by playDist and playBundle so one invocation naming both
        // runs the Nuxt build once. Stays always-out-of-date on purpose — declaring
        // inputs over frontend/ would miss the files a Nuxt config can legitimately
        // read from outside it (imported docs, the pinned Node/pnpm versions) and
        // would silently ship a stale SPA in a release artifact.
        project.tasks.register<PlayFrontendSpaTask>("playFrontendSpa") {
            group = "play1"
            description = "Build the Nuxt frontend: pnpm install, then nuxt generate into public/spa, or nuxt build into frontend/.output when nuxt.config sets ssr: true. Skipped when the app has no frontend/ directory."
            projectDir.set(project.layout.projectDirectory)
            pnpm.convention("pnpm")
            val frontendDir = project.layout.projectDirectory.dir("frontend").asFile
            onlyIf { frontendDir.isDirectory }
            outputs.upToDateWhen { false }
        }

        // PF-207: playFrontendSpa warns when frontend/package.json pins another pnpm than
        // the framework's; this moves the pin, and pnpm-lock.yaml with it.
        project.tasks.register<PlayPnpmSyncTask>("playPnpmSync") {
            group = "play1"
            description = "Pin frontend/package.json's packageManager to the pnpm this framework release builds frontends with, and refresh pnpm-lock.yaml with pnpm install"
            projectDir.set(project.layout.projectDirectory)
            pnpm.convention("pnpm")
            outputs.upToDateWhen { false }
        }

        // PF-216: the same rule for the Gradle wrapper. Every build warns while the wrapper names
        // another distribution or checksum than the framework's; this moves it.
        warnOnAnotherGradleWrapper(project)
        project.tasks.register<PlayGradleSyncTask>("playGradleSync") {
            group = "play1"
            description = "Move the Gradle wrapper (gradle/wrapper/, gradlew, gradlew.bat) to the distribution and checksum this framework release builds with, keeping the wrapper's other properties"
            rootDir.set(project.rootProject.layout.projectDirectory)
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayDistTask>("playDist") {
            group = "play1"
            description = "Package the application source + precompiled classes + frontend SPA as <rootProject.name>.zip (respects .gitignore + .distignore). Optional: -Poutput=<path>"
            dependsOn("playPrecompile", "playFrontendSpa")
            projectDir.set(project.layout.projectDirectory)
            projectName.set(project.name)
            val customOutput = project.providers.gradleProperty("output").orNull
            outputFile.set(
                if (customOutput != null && customOutput.isNotBlank()) {
                    project.layout.projectDirectory.file(customOutput)
                } else {
                    project.layout.projectDirectory.dir("dist").file("${project.name}.zip")
                }
            )
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayBundleTask>("playBundle") {
            group = "play1"
            description = "Self-contained <rootProject.name>-bundle.zip (source + precompiled + frontend SPA + framework + deps + bundled `play` launcher). Java 25+ is the only runtime dependency. Optional: -Poutput=<path>"
            dependsOn("extractPlayModules", "playPrecompile", "playFrontendSpa")
            projectDir.set(project.layout.projectDirectory)
            projectName.set(project.name)
            frameworkPath.set(ext.frameworkPath)
            frameworkVersion.set(ext.frameworkVersion)
            frameworkLib.from(frameworkLibFor(project, ext))
            playClasspath.from(playClasspathFor(project, ext, includeTestrunner = false))
            val customOutput = project.providers.gradleProperty("output").orNull
            outputFile.set(
                if (customOutput != null && customOutput.isNotBlank()) {
                    project.layout.projectDirectory.file(customOutput)
                } else {
                    project.layout.projectDirectory.dir("dist").file("${project.name}-bundle.zip")
                }
            )
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayAutotestTask>("playAutotest") {
            group = "play1"
            description = "Run application tests headlessly via FirePhoque. Optional: -Ptests=<Class,...> to run only the named test classes"
            dependsOn("extractPlayModules")
            // PF-94: keep build/classes/java/main/ coherent with app/ sources before
            // the test JVM forks. PropertiesEnhancer's javassist ClassPool walks the
            // JVM classpath in order; a stale Gradle compile output shadows the
            // freshly enhanced bytecode in tmp/classes/ and surfaces as a generic
            // FirePhoque exit=255 with the real NotFoundException buried in
            // logs/system.out.
            dependsOn("compileJava")

            frameworkPath.set(ext.frameworkPath)
            frameworkVersion.set(ext.frameworkVersion)
            httpPort.set(project.providers.gradleProperty("httpPort").map { it.toInt() })
            applicationPath.set(project.layout.projectDirectory)
            playClasspath.from(playClasspathFor(project, ext, includeTestrunner = true))

            runUnit.set(project.findProperty("runUnit")?.toString().toBoolean())
            runFunctional.set(project.findProperty("runFunctional")?.toString().toBoolean())
            project.findProperty("webclientTimeout")?.toString()?.let { webclientTimeout.set(it) }
            // -Ptests=Foo,models.BarTest (from `play autotest --tests=...`) restricts
            // the headless run to the named test classes; FirePhoque does the matching.
            project.findProperty("tests")?.toString()?.let { testClasses.set(it) }

            outputs.upToDateWhen { false }
        }

        project.tasks.register<Delete>("playClean") {
            group = "play1"
            description = "Delete the tmp/ directory"
            delete(project.layout.projectDirectory.dir("tmp"))
        }

        registerPlayJvmTask(project, ext, "playEvolutions",
            description = "Run Play DB Evolutions. Optional: -Pmode=apply|resolve|markApplied",
            playIdOverride = null,
            extraSysprops = project.providers.gradleProperty("mode").orNull
                ?.takeIf { it.isNotBlank() }
                ?.let { listOf("-Dmode=$it") }
                ?: emptyList(),
            includeHttpPort = false,
            mainClassName = "play.db.Evolutions")

        project.tasks.register<PlaySecretTask>("playSecret") {
            group = "play1"
            description = "Generate a new application secret and write to certs/.env"
            applicationPath.set(project.layout.projectDirectory)
            outputs.upToDateWhen { false }
        }

        project.tasks.register("playVersion") {
            group = "play1"
            description = "Print the Play framework version"
            val ver = ext.frameworkVersion
            doLast {
                println(ver.get())
            }
        }

        project.tasks.register("playClasspath") {
            group = "play1"
            description = "Print the computed classpath"
            val cp = playClasspathFor(project, ext, includeTestrunner = false)
            doLast {
                cp.files.sortedBy { it.absolutePath }.forEach { println(it.absolutePath) }
            }
        }

        project.tasks.register<PlayStartTask>("playStart") {
            group = "play1"
            description = "Start the application in the background. Optional: -Ppid-file=<name>"
            dependsOn("extractPlayModules")
            // PF-94: same staleness trap as playRun/playAutotest — see the
            // comment in registerPlayJvmTask.
            dependsOn("compileJava")
            applicationPath.set(project.layout.projectDirectory)
            frameworkPath.set(ext.frameworkPath)
            frameworkVersion.set(ext.frameworkVersion)
            // -PplayId is the only override channel; absent means "" (no %prefix override).
            // -PhttpPort / -PhttpsPort absent means "let conf decide" (Property stays not-present).
            playId.set(project.providers.gradleProperty("playId").orElse(""))
            httpPort.set(project.providers.gradleProperty("httpPort").map { it.toInt() })
            httpsPort.set(project.providers.gradleProperty("httpsPort").map { it.toInt() })
            pidFileOverride.set(project.providers.gradleProperty("pid-file").orElse(""))
            // -PjvmArgs="..." carries 1.12-style JVM tuning forwarded by the
            // play wrapper from the user's command line.
            extraJvmArgs.set(project.providers.gradleProperty("jvmArgs").orElse(""))
            // PF-213: Nuxt's server beside Play, same names as the bundle launcher's.
            node.set(project.providers.environmentVariable("PLAY_NODE").orElse("node"))
            frontendWait.set(project.providers.environmentVariable("PLAY_FRONTEND_WAIT").orElse("120"))
            playClasspath.from(playClasspathFor(project, ext, includeTestrunner = false))
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayStopTask>("playStop") {
            group = "play1"
            description = "Stop the running application. Optional: -Ppid-file=<name>"
            applicationPath.set(project.layout.projectDirectory)
            pidFileOverride.set(project.providers.gradleProperty("pid-file").orElse(""))
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayRestartTask>("playRestart") {
            group = "play1"
            description = "Restart the running application. Optional: -Ppid-file=<name>"
            dependsOn("extractPlayModules")
            // PF-94: same staleness trap as playRun/playAutotest — see the
            // comment in registerPlayJvmTask.
            dependsOn("compileJava")
            applicationPath.set(project.layout.projectDirectory)
            frameworkPath.set(ext.frameworkPath)
            frameworkVersion.set(ext.frameworkVersion)
            playId.set(project.providers.gradleProperty("playId").orElse(""))
            httpPort.set(project.providers.gradleProperty("httpPort").map { it.toInt() })
            httpsPort.set(project.providers.gradleProperty("httpsPort").map { it.toInt() })
            pidFileOverride.set(project.providers.gradleProperty("pid-file").orElse(""))
            extraJvmArgs.set(project.providers.gradleProperty("jvmArgs").orElse(""))
            // PF-213: Nuxt's server beside Play, same names as the bundle launcher's.
            node.set(project.providers.environmentVariable("PLAY_NODE").orElse("node"))
            frontendWait.set(project.providers.environmentVariable("PLAY_FRONTEND_WAIT").orElse("120"))
            playClasspath.from(playClasspathFor(project, ext, includeTestrunner = false))
            outputs.upToDateWhen { false }
        }

        // PF-185. No dependency on playPrecompile or compileJava: the training run
        // starts from the precompiled classes that are there, and precompiling
        // deletes precompiled/ under an instance that may be running from it.
        project.tasks.register<PlayAotGenTask>("playAotGen") {
            group = "play1"
            description = "Training run that writes the JDK's AOT cache (build/play/aot/app.aot), which a start with -Dprecompiled=true then uses. Optional: -PhttpPort=<port>"
            dependsOn("extractPlayModules")
            applicationPath.set(project.layout.projectDirectory)
            frameworkPath.set(ext.frameworkPath)
            frameworkVersion.set(ext.frameworkVersion)
            playId.set(project.providers.gradleProperty("playId").orElse(""))
            httpPort.set(project.providers.gradleProperty("httpPort").map { it.toInt() })
            httpsPort.set(project.providers.gradleProperty("httpsPort").map { it.toInt() })
            extraJvmArgs.set(project.providers.gradleProperty("jvmArgs").orElse(""))
            timeoutSeconds.set(project.providers.environmentVariable("PLAY_AOT_TIMEOUT").orElse("120"))
            playClasspath.from(playClasspathFor(project, ext, includeTestrunner = false))
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayPidTask>("playPid") {
            group = "play1"
            description = "Show the PID of the running application. Optional: -Ppid-file=<name>"
            applicationPath.set(project.layout.projectDirectory)
            pidFileOverride.set(project.providers.gradleProperty("pid-file").orElse(""))
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayOutTask>("playOut") {
            group = "play1"
            description = "Tail the logs/system.out file. Optional: -Ppid-file=<name>"
            applicationPath.set(project.layout.projectDirectory)
            pidFileOverride.set(project.providers.gradleProperty("pid-file").orElse(""))
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayModulesInfoTask>("playModulesInfo") {
            group = "play1"
            description = "List the modules that would be loaded for this app"
            applicationPath.set(project.layout.projectDirectory)
            frameworkPath.set(ext.frameworkPath)
            playId.set(project.providers.gradleProperty("playId").orElse(""))
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayJavadocTask>("playJavadoc") {
            group = "play1"
            description = "Generate Javadoc for the application. Optional: -Pinclude-modules (include declared module sources), -Plinks (add external API doc links)"
            dependsOn("extractPlayModules")
            applicationPath.set(project.layout.projectDirectory)
            frameworkPath.set(ext.frameworkPath)
            frameworkVersion.set(ext.frameworkVersion)
            modules.set(ext.modules)
            playClasspath.from(playClasspathFor(project, ext, includeTestrunner = false))
            withLinks.set(project.providers.gradleProperty("links").map { true }.orElse(false))
            includeModules.set(project.providers.gradleProperty("include-modules").map { true }.orElse(false))
            outputs.upToDateWhen { false }
        }

        project.tasks.register<PlayStatusTask>("playStatus") {
            group = "play1"
            description = "Report whether the application is running and dump /@status JSON if reachable. Optional: -Ppid-file=<name>, -PhttpPort=<port>"
            applicationPath.set(project.layout.projectDirectory)
            pidFileOverride.set(project.providers.gradleProperty("pid-file").orElse(""))
            httpPort.set(project.providers.gradleProperty("httpPort").map { it.toInt() })
            outputs.upToDateWhen { false }
        }
    }

    private fun configureSourceSets(project: Project, ext: Play1Extension) {
        val javaExt = project.extensions.getByType<JavaPluginExtension>()
        // Pin a Java 25 toolchain. The framework jar is built with Java 25
        // (class file 69), so apps must compile with a JDK that can read
        // class 69 bytecode (-> JDK 25+). Without this, environments that
        // resolve `java` to an older JDK (jenv shims, asdf, system Java)
        // produce "class file has wrong version 69.0, should be 65.0"
        // while reading play.mvc.Controller. Gradle auto-detects installed
        // JDKs (~/.gradle/jdks, /Library/Java/JavaVirtualMachines, etc.);
        // if no Java 25 is available, set
        // org.gradle.java.installations.auto-download=true in
        // ~/.gradle/gradle.properties to let Gradle fetch one.
        javaExt.toolchain.languageVersion.set(JavaLanguageVersion.of(25))
        val frameworkClasspath = project.files(
            ext.frameworkPath.file(ext.frameworkVersion.map { "framework/play-$it.jar" }),
            frameworkLibFor(project, ext),
            project.fileTree("lib") { include("**/*.jar") },
            project.fileTree("modules") { include("*/lib/*.jar") }
        )
        javaExt.sourceSets.named("main").configure {
            java.setSrcDirs(listOf("app"))
            resources.setSrcDirs(listOf("conf"))
            compileClasspath += frameworkClasspath
        }
        javaExt.sourceSets.named("test").configure {
            java.setSrcDirs(listOf("test"))
            compileClasspath += frameworkClasspath
        }
    }

    /**
     * PF-229: `java.enablePreview=true` in application.conf compiles the application with
     * --enable-preview. Play's own javac, whose classes are the ones Play defines, reads the key
     * itself; compileJava and compileTestJava, where an application's compiler plugins check the
     * same sources, get the flag here, and Gradle's test task, which runs what they compile, its
     * JVM option. The Play JVMs get the option from confJvmArgs. Read without a play id: Gradle
     * compiles once for every one, and `play precompile`, in test mode, writes the classes that a
     * production start loads. The configuration cache records the file as an input.
     */
    private fun configurePreview(project: Project) {
        val conf = project.providers.fileContents(project.layout.projectDirectory.file("conf/application.conf")).asText
        fun previewEnabled() = enablesPreview(conf.orNull?.let { activeValue(it, PREVIEW_KEY) })
        project.tasks.withType(JavaCompile::class.java).configureEach {
            if (previewEnabled()) options.compilerArgs.add(ENABLE_PREVIEW)
        }
        project.tasks.withType(Test::class.java).configureEach {
            if (previewEnabled()) jvmArgs(ENABLE_PREVIEW)
        }
    }

    /**
     * PF-230: Gradle's test task runs the application's test/ classes on the JUnit Platform, in
     * [Play1Extension.testJvms] JVMs (maxParallelForks), each of which runs its classes one at a
     * time, Gradle's own default. Every JVM is a test-mode application of its own:
     * play.test.PlayTestSession, which -Dplay.test.startApplication=true turns on, starts Play in
     * it before the first class loads, with the HTTP server on a port the system picks, and each
     * class runs in a job of its own as under /@tests. So a process-global, the in-memory database
     * included, belongs to one JVM. The JVM gets what playAutotest's server JVM gets: the Play
     * classpath in test mode, the JUL and log4j properties ahead of the conf's flags (as
     * systemProperty, as in registerPlayJvmTask), confJvmArgs for play id test, certs/.env under
     * the host environment, and an ephemeral secret when neither provides one, both when the task
     * runs (see applyLaunchEnvironment). app/ and test/ are inputs because Play compiles them from
     * source: a template or a fixture is no class file Gradle would see change. certs/.env is one
     * too; an environment variable is not, so a build that changes only one reruns with --rerun.
     * PF-264: Gradle deals the classes to the JVMs in turn, and each runs its share only once the
     * deal is over, so the JVMs share one queue instead, and each takes the waiting class that took
     * longest last time as soon as it frees (play.test.TestQueue). PF-267: the queue, with the
     * classes' times, is in Gradle's project cache directory, which a clean build leaves alone.
     */
    private fun configureTestTask(project: Project, ext: Play1Extension) {
        val appDir = project.projectDir
        val frameworkJar = ext.frameworkPath.file(ext.frameworkVersion.map { "framework/play-$it.jar" })
        val playVersion = ext.frameworkVersion
        val jvms = project.providers.gradleProperty("testJvms").map { it.trim().toInt() }.orElse(ext.testJvms)
        // After the build script, which sets play1 { testJvms }: an eager tasks.withType<Test> { }
        // above the play1 block realizes the task, and with it the configure action below, first.
        project.afterEvaluate {
            tasks.named("test", Test::class.java).configure {
                maxParallelForks = jvms.get().also {
                    if (it < 1) throw GradleException("testJvms must be 1 or more, not $it")
                }
            }
        }
        // PF-264: the JVMs share one queue of the classes. PF-267: not in build/, where a clean
        // build or a CI workspace wipe took the classes' times with it and the next run took its
        // classes in name order, but where Gradle keeps the configuration cache. The queue an
        // earlier plugin kept in build/ is carried over.
        val settingsDir = project.layout.settingsDirectory.asFile
        val testQueue = testQueueDir(project.gradle.startParameter.projectCacheDir ?: File(settingsDir, ".gradle"), project.path)
        val oldTestQueue = project.layout.buildDirectory.dir("play/test-queue")
        val testQueueHistory = File(testQueue, "durations").let { if (it.startsWith(settingsDir)) it.relativeTo(settingsDir) else it }
        project.tasks.named("test", Test::class.java).configure {
            useJUnitPlatform()
            testLogging.exceptionFormat = TestExceptionFormat.FULL
            val testSourceSet = project.extensions.getByType<JavaPluginExtension>().sourceSets.getByName("test")
            classpath = testSourceSet.runtimeClasspath + playClasspathFor(project, ext, includeTestrunner = true)
            inputs.files(project.fileTree("app"), project.fileTree("test"))
                .withPropertyName("playSources").withPathSensitivity(PathSensitivity.RELATIVE)
            // A collection, which records a missing file as missing; a declared file must exist.
            inputs.files(File(appDir, "certs/.env")).withPropertyName("dotEnv").withPathSensitivity(PathSensitivity.RELATIVE)

            jvmArgs(
                "--enable-native-access=ALL-UNNAMED",
                "-Dfile.encoding=utf-8",
                "-Dapplication.path=${appDir.absolutePath}",
                "-Dplay.id=test"
            )
            systemProperty(JUL_MANAGER_PROPERTY, LOG4J_JUL_MANAGER)
            systemProperty(LOG4J_SHUTDOWN_HOOK_PROPERTY, "false")
            systemProperty(START_APPLICATION_PROPERTY, "true")
            jvmArgumentProviders.add(CommandLineArgumentProvider {
                listOf("-Dplay.version=${playVersion.get()}", "-javaagent:${frameworkJar.get().asFile.absolutePath}",
                    "-D$TEST_QUEUE_PROPERTY=${testQueue.absolutePath}")
            })
            // Not Gradle's own defaults for a test JVM, -Xmx512m and -ea, which no Play JVM has.
            // Gradle passes -Xmx512m whenever the task names no heap, and puts its -Xmx after every
            // other option, where it would beat jvm.memory's heap flags; so the task names the heap
            // those flags give, the JVM's own default without any, as playAutotest's server JVM
            // has it (testJvmMaxHeap). A build script's maxHeapSize still wins. An assert in the
            // application's code is not checked, as under /@tests.
            val confArgs = confJvmArgs(appDir, "test")
            physicalMemory()?.let { maxHeapSize = testJvmMaxHeap(confArgs, it) }
            enableAssertions = false
            // configurePreview may have added the flag already, for the key without a play id
            confArgs.filterNot { it == ENABLE_PREVIEW && it in jvmArgs.orEmpty() }.forEach { jvmArgs(it) }

            doFirst { applyLaunchEnvironment(this as Test, appDir, testMode = true, logger) }
            // The queue's engine runs Jupiter's tests itself (play.test.QueueTestEngine), so Jupiter
            // is left out, unless the framework is one from before PF-264: frameworkVersion is the
            // application's, not this plugin's, and such a framework's Jupiter runs them as before.
            doFirst {
                prepareTestQueue(testQueue, oldTestQueue.get().asFile)
                if (hasTestQueueEngine(frameworkJar.get().asFile)) {
                    ((this as Test).options as JUnitPlatformOptions).excludeEngines(JUPITER_ENGINE)
                }
            }
            addTestListener(TestQueueSummary(testQueue, testQueueHistory.path))
        }
    }

    private fun physicalMemory(): Long? =
        (java.lang.management.ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.totalMemorySize

    /** framework/lib's jars, less those of the libraries the application manages (PF-192). */
    private fun frameworkLibFor(project: Project, ext: Play1Extension): FileCollection = project.files(project.provider {
        val fwDir = ext.frameworkPath.get().asFile
        val managed = ext.appManagedLibraries.get().toSet()
        project.fileTree(File(fwDir, "framework/lib")) {
            include("**/*.jar")
            exclude(readLibCoordinates(fwDir).filter { it.module in managed }.map { it.jar })
        }
    })

    /**
     * PF-192: makes framework/lib the only copy of each library the fork ships. A jar there is
     * a plain file to Gradle, which therefore resolved the application's own copy of the same
     * library beside it, and with the resolved jars ahead of framework/lib that copy won. Each
     * library in lib-coordinates.properties is excluded from the configurations framework/lib
     * joins, except one the application manages, whose jar frameworkLibFor leaves out instead.
     */
    private fun alignWithFrameworkLib(project: Project, ext: Play1Extension) {
        val fwDir = ext.frameworkPath.orNull?.asFile ?: return
        val shipped = readLibCoordinates(fwDir).groupBy { it.module }
        val managed = ext.appManagedLibraries.get().toSet()
        if (ext.importFrameworkBoms.get()) importFrameworkBoms(project, shipped, managed)
        val classpaths = CLASSPATHS_BESIDE_FRAMEWORK_LIB.mapNotNull { project.configurations.findByName(it) }
        val declared = classpaths.flatMap { it.hierarchy }.distinct().flatMap { cfg ->
            cfg.dependencies.withType(ExternalModuleDependency::class.java).map { cfg.name to it }
        }

        for ((module, jars) in shipped) {
            if (module in managed) continue
            classpaths.forEach { it.exclude(mapOf("group" to jars.first().group, "module" to jars.first().artifact)) }
        }
        for ((cfg, dep) in declared) {
            val module = "${dep.group}:${dep.name}"
            val jars = shipped[module] ?: continue
            if (module in managed) continue
            project.logger.warn(
                "~ WARNING: $cfg(\"$module${dep.version?.let { ":$it" }.orEmpty()}\") has no effect: the application " +
                    "compiles and runs against $module ${jars.first().version} from framework/lib. Remove the " +
                    "declaration, or add \"$module\" to play1 { appManagedLibraries(...) } to keep the application's version."
            )
        }
        for (module in managed) {
            val jars = shipped[module]
            if (jars == null) {
                project.logger.warn("~ WARNING: play1 { appManagedLibraries } lists $module, which framework/lib does not ship")
                continue
            }
            val versions = declared.filter { (_, dep) -> "${dep.group}:${dep.name}" == module }.mapNotNull { it.second.version }.distinct()
            val appVersion = versions.joinToString(", ").ifEmpty { "the version the application's dependencies resolve" }
            project.logger.lifecycle(
                "~ $module is application-managed: $appVersion in place of the fork's ${jars.first().version} " +
                    "(${jars.joinToString(", ") { "framework/lib/${it.jar}" }} left off every classpath)"
            )
        }
        reportNewerRequests(project, ext, shipped, managed, classpaths)
    }

    /**
     * PF-193: a platform(...) on implementation for each family in FRAMEWORK_BOMS whose anchor
     * framework/lib ships, at the anchor's version. Not for a family whose anchor the application
     * manages, since that family's version is then the application's.
     */
    private fun importFrameworkBoms(project: Project, shipped: Map<String, List<LibJar>>, managed: Set<String>) {
        for ((anchor, bom) in FRAMEWORK_BOMS) {
            if (anchor in managed) continue
            val version = shipped[anchor]?.first()?.version ?: continue
            project.dependencies.add("implementation", project.dependencies.platform("$bom:$version"))
        }
    }

    /**
     * PF-194: the excludes drop every edge to a library framework/lib ships, and with it the
     * version that edge asked for, so a dependency built against a newer version ran on the
     * fork's copy without a word. This resolves the graph of the same declarations without the
     * excludes, metadata only, and warns once per library that a dependency asks for at a higher
     * version, or through a range the fork's version is outside of. Requests the classpaths never
     * see are left out: the application's own, which get the "has no effect" warning, and those
     * of a library framework/lib replaces or of anything only such a library brings in.
     */
    private fun reportNewerRequests(
        project: Project,
        ext: Play1Extension,
        shipped: Map<String, List<LibJar>>,
        managed: Set<String>,
        classpaths: List<Configuration>,
    ) {
        val replaced = shipped.keys - managed
        if (replaced.isEmpty() || classpaths.isEmpty()) return
        val buckets = classpaths.flatMap { it.hierarchy }.distinct()
        val graph = project.configurations.detachedConfiguration(*buckets.flatMap { it.dependencies }.map { it.copy() }.toTypedArray())
        graph.dependencyConstraints.addAll(buckets.flatMap { it.dependencyConstraints })
        val runtime = project.configurations.getByName("runtimeClasspath").attributes
        graph.attributes { runtime.keySet().forEach { @Suppress("UNCHECKED_CAST") copyAttribute(runtime, this, it as Attribute<Any>) } }

        // The check must not fail a build the classpaths themselves would resolve: this graph has
        // edges they do not, such as two strict versions of a library framework/lib replaces.
        val root = try {
            graph.incoming.resolutionResult.rootComponent.get()
        } catch (e: Exception) {
            project.logger.warn("~ WARNING: could not check the versions of framework/lib's libraries the application's dependencies ask for: ${e.message}")
            return
        }
        val requests = mutableMapOf<String, MutableSet<Pair<String, String>>>()
        val seen = mutableSetOf(root.id)
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            val component = queue.removeFirst()
            for (dependency in component.dependencies) {
                if (dependency.isConstraint) continue
                val requested = dependency.requested
                if (component != root && requested is ModuleComponentSelector && "${requested.group}:${requested.module}" in replaced) {
                    val constraint = requested.versionConstraint
                    val version = constraint.strictVersion.ifEmpty { constraint.requiredVersion }.ifEmpty { constraint.preferredVersion }
                    val requester = component.moduleVersion?.let { "${it.group}:${it.name}:${it.version}" } ?: component.id.displayName
                    requests.getOrPut("${requested.group}:${requested.module}") { mutableSetOf() }.add(requester to version)
                }
                val selected = (dependency as? ResolvedDependencyResult)?.selected ?: continue
                if (selected.moduleVersion?.let { "${it.group}:${it.name}" } in replaced) continue
                if (seen.add(selected.id)) queue.add(selected)
            }
        }

        val warnings = requests.toSortedMap().mapNotNull { (module, asks) ->
            val fork = shipped.getValue(module).first().version
            asks.filter { (_, version) -> asksBeyond(version, fork) }.takeIf { it.isNotEmpty() }?.let { newerRequestWarning(module, fork, it) }
        }
        warnings.forEach { project.logger.warn(it) }
        val fail = project.providers.gradleProperty("failOnNewerLibraryRequests").map(String::toBoolean)
            .getOrElse(ext.failOnNewerLibraryRequests.get())
        if (fail && warnings.isNotEmpty()) {
            throw GradleException(
                "The application's dependencies ask for newer versions of libraries framework/lib ships, and " +
                    "failOnNewerLibraryRequests is on:\n" + warnings.joinToString("\n")
            )
        }
    }

    private fun <T : Any> copyAttribute(from: AttributeContainer, to: AttributeContainer, key: Attribute<T>) {
        to.attribute(key, from.getAttribute(key)!!)
    }

    private fun playClasspathFor(project: Project, ext: Play1Extension, includeTestrunner: Boolean): FileCollection {
        val frameworkJar = ext.frameworkPath.file(ext.frameworkVersion.map { "framework/play-$it.jar" })
        val testrunnerLib = project.provider {
            if (includeTestrunner) {
                project.fileTree(ext.frameworkPath.dir("modules/testrunner/lib").get().asFile) { include("**/*.jar") }
            } else {
                project.files()
            }
        }
        // Gradle-resolved Maven dependencies (implementation, etc.) live in main's
        // runtimeClasspath. Include them so consumers get their declared deps.
        val gradleRuntimeClasspath = project.provider {
            val javaExt = project.extensions.findByType(org.gradle.api.plugins.JavaPluginExtension::class.java)
            javaExt?.sourceSets?.findByName("main")?.runtimeClasspath ?: project.files()
        }
        return project.files(
            project.layout.projectDirectory.dir("conf"),
            frameworkJar,
            project.configurations.named("playFramework"),
            gradleRuntimeClasspath,
            project.fileTree("lib") { include("**/*.jar") },
            project.fileTree("modules") { include("*/lib/*.jar") },
            frameworkLibFor(project, ext),
            testrunnerLib
        )
    }

    private fun registerPlayJvmTask(
        project: Project,
        ext: Play1Extension,
        taskName: String,
        description: String,
        playIdOverride: String?,
        extraSysprops: List<String>,
        includeHttpPort: Boolean,
        extraDependsOn: List<String> = emptyList(),
        mainClassName: String = "play.server.Server",
        // Whether to forward conf-declared instrumentation flags
        // (`javaagent.path`, `agentlib`, `jmx.*`) onto the spawned JVM.
        // True for tasks that execute application code (playRun, playTest,
        // playEvolutions). False for build-time tasks like playPrecompile
        // that spawn a JVM only to load classes and write .class files —
        // an attached agent has nothing to instrument and a JMX registry
        // has nothing to monitor, but a missing javaagent jar still fails
        // the JVM at `Agent_OnLoad`. `jvm.memory` (heap sizing) passes
        // through regardless: a large codebase can need extra heap to
        // compile templates even though no application code runs.
        inheritInstrumentation: Boolean = true,
        // PF-185: whether this task is a start of the application, which given
        // -Dprecompiled=true starts from the AOT cache when there is one (see
        // aotCacheArg). playRun only: the other tasks registered here are test
        // mode, the precompile itself and the evolutions tool.
        startsApplication: Boolean = false,
    ) {
        val isTestMode = playIdOverride?.startsWith("test") == true

        project.tasks.register<JavaExec>(taskName) {
            group = "play1"
            this.description = description
            dependsOn("extractPlayModules")
            // PF-94: ensure build/classes/java/main/ is rebuilt against current
            // app/ sources before the JVM forks. Without this, javassist's
            // ClassPool resolves cross-class field references against the stale
            // Gradle compile output (which sits on the runtime classpath via
            // sourceSets.main.runtimeClasspath) and PropertiesEnhancer throws
            // NotFoundException on any field added since the last compileJava.
            // UP-TO-DATE makes this free when nothing changed.
            dependsOn("compileJava")
            extraDependsOn.forEach { dependsOn(it) }

            mainClass.set(mainClassName)

            val frameworkJar = ext.frameworkPath.file(ext.frameworkVersion.map { "framework/play-$it.jar" })
            classpath = playClasspathFor(project, ext, isTestMode)

            jvmArgs(
                "--enable-native-access=ALL-UNNAMED",
                "-Dfile.encoding=utf-8",
                "-Dapplication.path=${project.projectDir.absolutePath}"
            )
            // PF-175: a systemProperty, not a -D in jvmArgs. Gradle emits system
            // properties ahead of jvmArgs, so here an app's own systemProperty(...)
            // replaces it and a -D from jvm.memory, -PjvmArgs or the app's jvmArgs(...)
            // lands after it; as a jvmArgs -D it would beat the first of those.
            systemProperty(JUL_MANAGER_PROPERTY, LOG4J_JUL_MANAGER)
            // PF-189: a systemProperty for the same reason.
            systemProperty(LOG4J_SHUTDOWN_HOOK_PROPERTY, "false")
            // Built-in tasks (playTest, playPrecompile, playAutotest) hardcode
            // playIdOverride = "test". For playRun and other "no override" tasks,
            // honor -PplayId from the command line; else default to empty (no
            // %prefix override applied).
            val effectivePlayId = playIdOverride
                ?: project.providers.gradleProperty("playId").orNull
                ?: ""
            jvmArgs("-Dplay.id=$effectivePlayId")
            // PF-146: -Dplay.version and the framework -javaagent derive from frameworkVersion /
            // frameworkPath. Supply them via a jvmArgumentProvider so the values are resolved at
            // EXECUTION time, not when the task is realized. `gradle tasks` / `gradle help` / IDE
            // sync realize every task; resolving frameworkPath eagerly here would fail a bare apply
            // that hasn't set frameworkPath (it has no convention) — breaking task listing and IDE
            // import. (These two args therefore land at the end of the JVM arg list; -Dplay.version
            // is position-independent and the framework agent loading after any conf/-PjvmArgs agent
            // is harmless — app/APM agents that want to instrument first now do.)
            val playVersionProvider = ext.frameworkVersion
            val javaagentPathProvider = frameworkJar.map { it.asFile.absolutePath }
            jvmArgumentProviders.add(CommandLineArgumentProvider {
                listOf(
                    "-Dplay.version=${playVersionProvider.get()}",
                    "-javaagent:${javaagentPathProvider.get()}"
                )
            })
            val confArgs = confJvmArgs(project.projectDir, effectivePlayId)
            val effectiveConfArgs = if (inheritInstrumentation) confArgs else confArgs.filterNot {
                it.startsWith("-javaagent:") ||
                    it.startsWith("-agentlib:") ||
                    it.startsWith("-Dcom.sun.management.jmxremote") ||
                    it.startsWith("-Djava.rmi.server.hostname=")
            }
            effectiveConfArgs.forEach { jvmArgs(it) }
            extraSysprops.forEach { jvmArgs(it) }

            // -PjvmArgs="..." carries 1.12-style JVM tuning flags that the
            // `play` wrapper accumulated from the user's command line
            // (-Xms, -Xmx, -XX:*, -D*, -javaagent:*, -agentlib:*).
            // Split on whitespace and forward each as a separate jvmArg so
            // the JVM sees them as discrete argv slots, not one giant string.
            project.providers.gradleProperty("jvmArgs").orNull?.let { extra ->
                extra.split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { jvmArgs(it) }
            }

            // PF-184: certs/.env only fills in what the host leaves undefined, as in spawnPlay and
            // playAutotest, and a test-mode JVM gets an ephemeral secret when neither defines it,
            // when the task runs (PF-230, see applyLaunchEnvironment).
            val launchDir = project.projectDir
            doFirst { applyLaunchEnvironment(this as JavaExec, launchDir, isTestMode, logger) }

            // Only pass --http.port / --https.port when -PhttpPort / -PhttpsPort
            // was supplied; otherwise let conf/application.conf decide.
            if (includeHttpPort) {
                project.providers.gradleProperty("httpPort").orNull?.let {
                    args("--http.port=$it")
                }
                project.providers.gradleProperty("httpsPort").orNull?.let {
                    args("--https.port=$it")
                }
            }

            standardInput = System.`in`

            if (startsApplication) {
                val appDir = project.projectDir
                // At execution time: only then does the list hold what the build
                // script's own jvmArgs(...) and systemProperty(...) added.
                doFirst {
                    val exec = this as JavaExec
                    val launchArgs = exec.allJvmArgs
                    val aot = if (isPrecompiledStart(launchArgs)) aotCacheArg(appDir, launchArgs) else null
                    if (aot != null) {
                        // In front, where spawnPlay puts it: conf and command line follow.
                        exec.jvmArgs = listOf(aot) + exec.jvmArgs.orEmpty()
                        exec.classpath = exec.classpath.filter { it.isFile }
                    }
                }

                // PF-213: a PROD run of an application that holds Nuxt's server runs it beside
                // the foreground Play. Through a build service, which Gradle closes when the
                // build ends, so that a run ending in a failure or a cancellation stops it too.
                val runPlayId = effectivePlayId
                val runHttpPort = project.providers.gradleProperty("httpPort").orNull?.toIntOrNull()
                val runNode = project.providers.environmentVariable("PLAY_NODE").orElse("node")
                val runWait = project.providers.environmentVariable("PLAY_FRONTEND_WAIT").orElse("120")
                val nuxtServer: Provider<NuxtServerService> =
                    project.gradle.sharedServices.registerIfAbsent("play1NuxtServer", NuxtServerService::class.java) {}
                usesService(nuxtServer)
                doFirst {
                    if (runsFrontendServer(appDir, runPlayId)) {
                        frontendPreflight(appDir, runNode.get())
                        val launch = frontendLaunch(appDir, runPlayId, runHttpPort, frontendStopFileFor(frontendPidFile(File(appDir, "server.pid"))))
                        logger.lifecycle("~ Nuxt's server starts once Play listens on ${launch.playHost}:${launch.playPort}")
                        nuxtServer.get().startAfterPlay(appDir, runNode.get(), launch, frontendWaitSeconds(runWait.get()), logger)
                    } else if (frontendServerEntry(appDir).isFile) {
                        logger.lifecycle(FRONTEND_DEV_NOTE)
                    }
                }
                doLast {
                    nuxtServer.get().stop(logger)
                }
            }
        }
    }
}

@DisableCachingByDefault(because = "Local extraction of bundled module archives into the project tree; reproduced cheaply from the framework install, so the build cache adds no value")
abstract class ExtractPlayModulesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val moduleZips: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val frameworkModules: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val archiveOps: ArchiveOperations

    @get:Inject
    abstract val fileSystemOps: FileSystemOperations

    @TaskAction
    fun extract() {
        val outDir = outputDir.get().asFile
        moduleZips.forEach { zip ->
            val baseName = zip.nameWithoutExtension
            val moduleName = if (baseName.contains("-"))
                baseName.substringBeforeLast('-')
            else baseName
            extractZip(zip, outDir.resolve(moduleName))
        }
        frameworkModules.forEach { srcDir ->
            extractDir(srcDir, outDir.resolve(srcDir.name))
        }
    }

    // Manual extraction (java.io.File / java.util.zip) instead of
    // fileSystemOps.copy + archiveOps.zipTree. Gradle's CopySpec preserves
    // source file permissions, so when the source is a read-only install
    // (e.g. modules/docviewer under a root-owned install) the extracted
    // files land with the read-only mode, and subsequent overwrites/cleanups
    // fail with "Permission denied". java.io.File.copyTo + ZipFile.getInputStream
    // create destination files under the user's umask regardless of source
    // mode, which is what we want.
    private fun extractZip(zip: File, dest: File) {
        fileSystemOps.delete { delete(dest) }
        dest.mkdirs()
        java.util.zip.ZipFile(zip).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val out = File(dest, entry.name)
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { input ->
                        out.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
        }
    }

    private fun extractDir(srcDir: File, dest: File) {
        fileSystemOps.delete { delete(dest) }
        dest.mkdirs()
        srcDir.walkTopDown().forEach { src ->
            val rel = src.toRelativeString(srcDir)
            if (rel.isEmpty()) return@forEach
            val target = File(dest, rel)
            if (src.isDirectory) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                src.copyTo(target, overwrite = true)
            }
        }
    }
}

@DisableCachingByDefault(because = "Packaging task whose inputs are resolved at execution time from the framework install and project tree, not declared as cacheable inputs")
abstract class PlayDistTask : DefaultTask() {
    @get:Internal
    abstract val projectDir: DirectoryProperty

    @get:Internal
    abstract val projectName: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    /**
     * A jar to ship as the application's precompiled classes, in place of the one this task
     * packs from precompiled/java: the output of a build step that rewrites the classes,
     * ProGuard for one, which takes playPrecompiledJar's jar as its input.
     */
    @get:InputFile
    @get:Optional
    abstract val precompiledJar: RegularFileProperty

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun dist() {
        val projDir = projectDir.get().asFile
        val outFile = outputFile.get().asFile
        // rootProject.name from settings.gradle.kts — used for both the zip
        // filename (set at registration) and the inner directory prefix, so a
        // project whose directory differs from rootProject.name still gets a
        // consistently-named archive.
        val appName = projectName.get()

        // The SPA at public/spa/ is built by the playFrontendSpa task this one
        // depends on, so it is already on disk by the time this action runs.

        // Source file list from git: tracked + untracked-not-gitignored.
        // Honors all .gitignore files, including frontend/.gitignore (which
        // keeps node_modules/ and .output/ out of the zip).
        val gitOutput = ByteArrayOutputStream()
        execOps.exec {
            commandLine("git", "ls-files", "--cached", "--others", "--exclude-standard")
            workingDir = projDir
            standardOutput = gitOutput
        }
        val gitFiles = gitOutput.toString(Charsets.UTF_8)
            .lineSequence()
            .filter { it.isNotBlank() }
            .toList()

        // Force-include the build outputs this task just produced. Typical
        // application .gitignore files exclude precompiled/ and public/spa/
        // (they're regenerated build artifacts), so git ls-files won't list
        // them — but excluding them from the dist defeats the purpose of
        // running playPrecompile + nuxi generate. .distignore (applied below)
        // still gets the final say, so users can exclude specific files
        // within these trees if needed.
        val forcedRoots = forcedBuildOutputRoots(projDir)
        val forcedFiles = forcedRoots.flatMap { root ->
            root.walkTopDown()
                .filter { it.isFile }
                .map { it.relativeTo(projDir).path.replace(File.separatorChar, '/') }
                .toList()
        }
        val allFiles = (gitFiles + forcedFiles).distinct().sorted()

        val distignore = projDir.resolve(".distignore")
        val ignorePrefixes = if (distignore.isFile) {
            distignore.readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
        } else emptyList()

        val outRel = outFile.parentFile.relativeTo(projDir).path
        val outRelPrefix = if (outRel.isEmpty()) null else "$outRel/"

        outFile.parentFile.mkdirs()
        if (outFile.exists()) outFile.delete()

        // Use the JDK's ZipFileSystem provider with enablePosixFileAttributes
        // so the source file's executable bit (0755 vs 0644) is preserved in
        // the zip entry's Unix mode field. Plain ZipOutputStream has no public
        // setter for external attributes, so shell scripts and other +x files
        // would lose their executable bit on extract — `unzip` falls back to
        // the umask and shell scripts come out as 0644.
        val zipPath = outFile.toPath()
        val env = mapOf(
            "create" to "true",
            "enablePosixFileAttributes" to "true",
        )
        FileSystems.newFileSystem(zipPath, env).use { zipfs ->
            val precompiledClasses = sortedMapOf<String, File>()
            for (relpath in allFiles) {
                if (outRelPrefix != null && relpath.startsWith(outRelPrefix)) continue
                if (ignorePrefixes.any { relpath.startsWith(it) }) continue
                val srcFile = projDir.resolve(relpath)
                if (!srcFile.isFile) continue
                if (relpath.startsWith(PRECOMPILED_TREE)) {
                    precompiledClasses[relpath.removePrefix(PRECOMPILED_TREE)] = srcFile
                    continue
                }
                copyToZipfs(srcFile.toPath(), zipfs.getPath("/$appName/$relpath"))
            }
            addPrecompiledJar(zipfs.getPath("/$appName/$PRECOMPILED_JAR"), precompiledJar.orNull?.asFile, precompiledClasses)
        }
        logger.lifecycle("Distribution created at ${outFile.absolutePath}")
    }
}

@DisableCachingByDefault(because = "Boots the app and runs its test suite as a side effect; produces no cacheable output")
abstract class PlayAutotestTask : DefaultTask() {
    @get:Internal abstract val frameworkPath: DirectoryProperty
    @get:Internal abstract val frameworkVersion: Property<String>
    @get:Internal abstract val httpPort: Property<Int>
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val playClasspath: ConfigurableFileCollection

    @get:Input @get:Optional abstract val runUnit: Property<Boolean>
    @get:Input @get:Optional abstract val runFunctional: Property<Boolean>
    @get:Input @get:Optional abstract val webclientTimeout: Property<String>
    @get:Input @get:Optional abstract val testClasses: Property<String>

    @get:Inject abstract val fileSystemOps: FileSystemOperations

    @TaskAction
    fun runAutotest() {
        val appDir = applicationPath.get().asFile
        val fwPath = frameworkPath.get().asFile

        // Parity with the legacy `app.check()` — surface a clear error before we
        // start spawning JVMs. Without this, missing conf/routes manifests as a
        // cryptic NPE deep in Play.bootstrap.
        val routesFile = File(appDir, "conf/routes")
        val confFile = File(appDir, "conf/application.conf")
        if (!routesFile.isFile || !confFile.isFile) {
            throw GradleException(
                "~ Oops. conf/routes or conf/application.conf missing.\n" +
                "~ ${appDir.absolutePath} does not seem to host a valid application."
            )
        }

        val confText = confFile.readText()
        // Load certs/.env up front so PLAY_TEST_PORT (and any other vars)
        // can influence Gradle-side port resolution as well as the spawned
        // Play subprocess. Without this, parallel `play autotest` runs across
        // git worktrees collide on a single conf-derived port; the kill-step
        // below would HTTP-POST /@kill to sibling worktrees' live test servers.
        val dotenv = loadDotEnv(File(appDir, "certs/.env"))
        // Resolve conf values with %test prefix priority — playAutotest always
        // runs with play.id=test, so %test.<key> overrides <key>. Without this,
        // FirePhoque would connect to the top-level http.port while the
        // framework actually bound to %test.http.port (or vice versa). Env-var
        // (PLAY_TEST_PORT) sits between explicit -PhttpPort and conf so an
        // operator can pin a per-worktree port without editing application.conf.
        val port = httpPort.orNull
            ?: (System.getenv("PLAY_TEST_PORT") ?: dotenv["PLAY_TEST_PORT"])?.toIntOrNull()
            ?: confValue(confText, "http.port", "test")?.toIntOrNull()
            ?: 9000
        val headlessBrowser = confValue(confText, "headlessBrowser", "test").orEmpty()
        val effectiveTimeout = webclientTimeout.orNull
            ?: confValue(confText, "webclient.timeout", "test")
        val version = frameworkVersion.get()

        killExistingInstance(port, timeoutMs = 200)

        fileSystemOps.delete {
            delete(File(appDir, "tmp"), File(appDir, "test-result"))
        }

        val extraSysprops = buildList {
            if (runUnit.getOrElse(false)) add("-DrunUnitTests")
            if (runFunctional.getOrElse(false)) add("-DrunFunctionalTests")
            effectiveTimeout?.let { add("-DwebclientTimeout=$it") }
            testClasses.orNull?.takeIf { it.isNotBlank() }?.let { add("-DtestClasses=$it") }
        }

        val logsDir = File(appDir, "logs").apply { mkdirs() }
        val systemOut = File(logsDir, "system.out").apply { writeText("") }
        val playJar = File(fwPath, "framework/play-$version.jar")

        val playCmd = buildList {
            add(javaExecutable())
            add("--enable-native-access=ALL-UNNAMED")
            add("-javaagent:${playJar.absolutePath}")
            // Ahead of confJvmArgs so a conf-set JUL manager still wins.
            add(JUL_LOG_MANAGER_ARG)
            add(LOG4J_SHUTDOWN_HOOK_ARG)
            addAll(confJvmArgs(appDir, "test"))
            add("-Dfile.encoding=utf-8")
            add("-Dapplication.path=${appDir.absolutePath}")
            add("-Dplay.id=test")
            add("-Dplay.version=$version")
            addAll(extraSysprops)
            add("-classpath")
            add(playClasspath.asPath)
            add("play.server.Server")
            add("--http.port=$port")
        }

        logger.lifecycle("~ Starting Play in test mode...")
        val playPb = ProcessBuilder(playCmd)
            .directory(appDir)
            .redirectOutput(systemOut)
            .redirectErrorStream(true)
        dotenv.forEach { (k, v) ->
            playPb.environment().putIfAbsent(k, v)
        }
        ensureTestSecret(appDir, dotenv)?.let { (varName, secret) ->
            playPb.environment().putIfAbsent(varName, secret)
            logger.lifecycle("~ Generated ephemeral $varName for this test run")
        }
        val playProcess = playPb.start()

        try {
            waitForReady(systemOut, playProcess)
            logger.lifecycle("~ Server is up and running")
            logger.lifecycle("~ Starting FirePhoque...")

            val fpCp = buildList {
                add(File(fwPath, "modules/testrunner/conf").absolutePath)
                add(File(fwPath, "modules/testrunner/lib/play-testrunner.jar").absolutePath)
                File(fwPath, "modules/testrunner/firephoque").listFiles()
                    ?.filter { it.name.endsWith(".jar") }
                    ?.forEach { add(it.absolutePath) }
            }

            val fpCmd = buildList {
                add(javaExecutable())
                add("--enable-native-access=ALL-UNNAMED")
                addAll(extraSysprops)
                add("-Djava.util.logging.config.file=logging.properties")
                add("-classpath")
                add(fpCp.joinToString(File.pathSeparator))
                add("-Dapplication.url=http://localhost:$port")
                // PF-206: FirePhoque refuses a server whose test results go to another
                // application's folder, before it runs or deletes anything there.
                add("-Dapplication.path=${appDir.absolutePath}")
                add("-DheadlessBrowser=$headlessBrowser")
                add("play.modules.testrunner.FirePhoque")
            }

            // Capture FirePhoque's stdout/stderr and forward each line through
            // logger.lifecycle so per-test result lines actually reach the user.
            // inheritIO() does NOT work here: under the Gradle daemon, fd 1 is a
            // protocol pipe to the Gradle client, not a terminal — bytes written
            // to it from a forked subprocess are silently dropped.
            val fpProcess = ProcessBuilder(fpCmd)
                .directory(appDir)
                .redirectErrorStream(true)
                .start()
            fpProcess.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { logger.lifecycle(it) }
            }
            val fpExit = fpProcess.waitFor()

            // PF-206: a run passes only when FirePhoque, which polls this application's
            // own result file for every class, exits 0 *and* the marker says passed. The
            // marker alone is written by whichever server answers /@tests/end on the
            // port, so a run that shared its port with another one could find a passed
            // marker beside classes that had gone ERROR.
            val testResultDir = File(appDir, "test-result")
            val passed = File(testResultDir, "result.passed").exists()
            val failed = File(testResultDir, "result.failed").exists()
            val classesFailed = failed || (passed && fpExit != 0)

            when {
                classesFailed -> {
                    logger.lifecycle("~ Some tests failed. See ${testResultDir.absolutePath} for results")
                    if (!failed) logger.lifecycle("~ test-result/result.passed is ignored: FirePhoque exited $fpExit, and the marker may come from another run on port $port")
                }
                passed -> logger.lifecycle("~ All tests passed")
            }

            killExistingInstance(port, timeoutMs = 500)

            when {
                classesFailed -> throw GradleException("Tests failed (FirePhoque exit=$fpExit)")
                !passed -> throw GradleException("Tests did not successfully complete (FirePhoque exit=$fpExit)")
            }
        } finally {
            if (playProcess.isAlive) {
                playProcess.destroy()
                if (!playProcess.waitFor(5, TimeUnit.SECONDS)) {
                    playProcess.destroyForcibly()
                }
            }
        }
    }

    private fun killExistingInstance(port: Int, timeoutMs: Int) {
        try {
            val conn = URI("http://localhost:$port/@kill").toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = 100
            conn.readTimeout = timeoutMs
            try { conn.inputStream.close() } catch (_: Exception) {}
        } catch (_: Exception) {
            // No existing server, or it killed itself before responding — both fine
        }
    }

    private fun waitForReady(systemOut: File, process: Process, timeoutSeconds: Int = 60) {
        val deadline = System.currentTimeMillis() + timeoutSeconds * 1000L
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive) {
                throw GradleException("Play process died before becoming ready. See ${systemOut.absolutePath}")
            }
            if (systemOut.exists() && systemOut.readText().contains("Server is up and running")) {
                return
            }
            Thread.sleep(200)
        }
        throw GradleException("Play did not become ready within ${timeoutSeconds}s")
    }

    private fun javaExecutable(): String {
        val javaHome = System.getProperty("java.home")
        return "$javaHome/bin/java"
    }
}

@DisableCachingByDefault(because = "Generates and writes an application secret as a side effect; not a cacheable transform")
abstract class PlaySecretTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty

    @TaskAction
    fun rotate() {
        val appDir = applicationPath.get().asFile
        val varName = readSecretVarName(File(appDir, "conf/application.conf"))
        val secret = generateSecret()
        val envFile = File(appDir, "certs/.env").apply { parentFile.mkdirs() }
        writeEnvVar(envFile, varName, secret)
        try {
            java.nio.file.Files.setPosixFilePermissions(envFile.toPath(),
                java.util.EnumSet.of(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE
                ))
        } catch (_: UnsupportedOperationException) { /* non-POSIX FS */ }
        ensureEnvExample(File(appDir, "certs/.env.example"), varName)
        logger.lifecycle("~ $varName written to ${envFile.absolutePath}")
        logger.lifecycle("~ Keep this value secret and consistent across all instances of your app.")
    }

    private fun writeEnvVar(envFile: File, varName: String, value: String) {
        val newLine = "$varName=$value"
        if (!envFile.exists()) {
            envFile.writeText(newLine + "\n")
            return
        }
        val lines = envFile.readLines().toMutableList()
        var replaced = false
        for (i in lines.indices) {
            val stripped = lines[i].trimStart()
            if (stripped.startsWith("$varName=") || stripped.startsWith("$varName ")) {
                lines[i] = newLine
                replaced = true
                break
            }
        }
        if (!replaced) lines.add(newLine)
        envFile.writeText(lines.joinToString("\n") + "\n")
    }

    private fun ensureEnvExample(exampleFile: File, varName: String) {
        if (exampleFile.exists()) return
        exampleFile.parentFile.mkdirs()
        exampleFile.writeText(buildString {
            appendLine("# Environment variables for this Play application.")
            appendLine("#")
            appendLine("# Copy this file to `certs/.env` (which is gitignored) and fill in real values:")
            appendLine("#     cp certs/.env.example certs/.env")
            appendLine()
            appendLine("$varName=")
        })
    }

}

private fun loadDotEnv(envFile: File): Map<String, String> {
    if (!envFile.isFile) return emptyMap()
    val out = linkedMapOf<String, String>()
    envFile.readLines().forEach { raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEach
        val eq = line.indexOf('=')
        if (eq <= 0) return@forEach
        val key = line.substring(0, eq).trim()
        val value = line.substring(eq + 1).trim().removeSurrounding("\"").removeSurrounding("'")
        out[key] = value
    }
    return out
}

private fun activeValue(config: String, key: String): String? {
    // [ \t], not \s: \s matches the line break too, so `key=` with nothing after
    // it used to capture the *next* line as its value. A blank value is unset.
    val m = Regex("""^${Regex.escape(key)}[ \t]*=[ \t]*(\S.*?)[ \t]*$""", RegexOption.MULTILINE).find(config)
    return m?.groupValues?.get(1)?.trim()
}

// %playId-aware lookup. Mirrors how Play 1's ConfigurationParser resolves
// `%test.<key>` to override `<key>` when play.id=test. Plain activeValue() is
// not prefix-aware, which is correct for the cert/HTTPS plumbing — but tasks
// that run with a hardcoded playId (playAutotest, playTest) must honor the
// %prefix or they'll disagree with the framework about which port/setting is
// active.
private fun confValue(config: String, key: String, playId: String): String? {
    if (playId.isNotEmpty()) {
        activeValue(config, "%$playId.$key")?.let { return it }
    }
    return activeValue(config, key)
}

// PF-176: what playStart and playRestart print about where output goes.
// logs/system.out is the one path the launcher creates itself, so it is named
// for what it holds -- console output -- rather than as "the log": an app's
// log4j2 file appender writes the application log to a path set inside the
// config that application.log.path names, which this (Gradle) JVM cannot read
// back. So the second line names that config for the active play id instead.
// bundle-play.sh prints the same two lines; keep the wording in step.
private fun outputBanner(appDir: File, playId: String): List<String> {
    val confFile = File(appDir, "conf/application.conf")
    val logConfig = if (confFile.isFile) confValue(confFile.readText(), "application.log.path", playId) else null
    return listOf(
        "~ console output (stdout/stderr) -> ${File(appDir, "logs/system.out").absolutePath}",
        logConfig?.takeIf { it.isNotBlank() }?.let { "~ application logging follows $it" }
            ?: "~ application logging follows the default log4j2 configuration (application.log.path is unset)",
    )
}

// PF-175: route java.util.logging into log4j2 through the log4j-jul bridge in
// framework/lib, so JUL-logging dependencies (Lucene, the OpenTelemetry SDK)
// reach the application's appenders instead of stderr. JUL reads the property
// once, before its first use, so it can only be a JVM arg. Every Play JVM
// carries it: registerPlayJvmTask, spawnPlay, playAutotest's server JVM, and
// bundle-play.sh (which spells it out itself). Each places it ahead of the
// conf- and command-line-supplied args (registerPlayJvmTask by making it a
// systemProperty -- see there), so an app that sets the property itself keeps
// its value: the JVM honours the last -D for a key.
private const val JUL_MANAGER_PROPERTY = "java.util.logging.manager"
private const val LOG4J_JUL_MANAGER = "org.apache.logging.log4j.jul.LogManager"
private const val JUL_LOG_MANAGER_ARG = "-D$JUL_MANAGER_PROPERTY=$LOG4J_JUL_MANAGER"

// PF-189: the first JUL call starts log4j before Play configures it, and where the
// classpath has no conf/ (a bundle, a start from the AOT cache) that context finds
// no config of the application's and registers log4j's own JVM shutdown hook. At
// SIGTERM that hook stopped the appenders while Play's hook was still in
// onApplicationStop, losing everything logged from there on. With it off, Play
// stops log4j itself, last (Play.shutdownHook). log4j reads the property when the
// first context starts, so like the JUL manager it is a JVM arg, set at the same
// four places and in the same slot, so an application's own =true still wins.
private const val LOG4J_SHUTDOWN_HOOK_PROPERTY = "log4j2.shutdownHookEnabled"
private const val LOG4J_SHUTDOWN_HOOK_ARG = "-D$LOG4J_SHUTDOWN_HOOK_PROPERTY=false"

// PF-192: the configurations whose jars end up beside framework/lib's: main and test
// compilation, to which configureSourceSets adds it, main's runtime, from which
// playClasspathFor builds every Play JVM's classpath, and, since Gradle's test task runs the
// application's tests with the Play classpath (PF-230), the tests' runtime.
private val CLASSPATHS_BESIDE_FRAMEWORK_LIB =
    listOf("compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath")

/** A jar of framework/lib with Maven coordinates (PF-192). */
internal data class LibJar(val jar: String, val group: String, val artifact: String, val version: String) {
    val module get() = "$group:$artifact"
}

/**
 * The jars of framework/lib that have coordinates, from the lib-coordinates.properties that
 * `ant jar` writes beside play-<version>.jar. A framework built before PF-192 has no such
 * file, and then nothing is excluded, as before.
 */
internal fun readLibCoordinates(frameworkDir: File): List<LibJar> {
    val file = File(frameworkDir, "framework/lib-coordinates.properties")
    if (!file.isFile) return emptyList()
    return file.readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .mapNotNull { line ->
            val parts = line.substringAfter('=').split(':')
            if (parts.size < 3) null else LibJar(line.substringBefore('='), parts[0], parts[1], parts[2])
        }
}

// PF-193: the BOM of each library family framework/lib ships, by the module whose version is the
// family's (an "anchor"): jackson-annotations, for one, is versioned 2.22 beside databind's
// 3.2.4. Only BOMs that manage their own family alone, which leaves out hibernate-platform and
// jaxb-bom, and each is published with every release of its anchor.
internal val FRAMEWORK_BOMS = listOf(
    "com.squareup.okhttp3:okhttp-jvm" to "com.squareup.okhttp3:okhttp-bom",
    "com.squareup.okio:okio-jvm" to "com.squareup.okio:okio-bom",
    "tools.jackson.core:jackson-databind" to "tools.jackson:jackson-bom",
    "io.netty:netty-common" to "io.netty:netty-bom",
    "io.micrometer:micrometer-core" to "io.micrometer:micrometer-bom",
    "io.prometheus:prometheus-metrics-core" to "io.prometheus:prometheus-metrics-bom",
    "org.apache.logging.log4j:log4j-api" to "org.apache.logging.log4j:log4j-bom",
    "org.jetbrains.kotlin:kotlin-stdlib" to "org.jetbrains.kotlin:kotlin-bom",
    "org.codehaus.groovy:groovy" to "org.codehaus.groovy:groovy-bom",
    "org.junit.jupiter:junit-jupiter-api" to "org.junit:junit-bom",
    "org.slf4j:slf4j-api" to "org.slf4j:slf4j-bom",
    "org.ow2.asm:asm" to "org.ow2.asm:asm-bom",
    "org.bouncycastle:bcprov-jdk18on" to "org.bouncycastle:bc-jdk18on-bom",
    "io.swagger.core.v3:swagger-core" to "io.swagger.core.v3:swagger-bom",
)

/**
 * Whether framework/lib's [fork] version leaves a request for [requested] unmet (PF-194): a
 * higher version, or a range or `+` prefix the fork's version is outside of. `latest.*` never is.
 */
internal fun asksBeyond(requested: String, fork: String): Boolean {
    val v = requested.trim()
    if (v.isEmpty() || v.startsWith("latest.")) return false
    if (v.endsWith("+")) return !fork.startsWith(v.dropLast(1))
    if (v.first() in "[](" && v.last() in "[])") {
        // "[1.0]" is a range of one version: lower and upper are then the same.
        val bounds = v.substring(1, v.length - 1).split(',')
        val lower = bounds.first().trim()
        val upper = bounds.last().trim()
        val fromLower = lower.isEmpty() || GradleVersionOrder.compare(fork, lower).let { it > 0 || it == 0 && v.first() == '[' }
        val toUpper = upper.isEmpty() || GradleVersionOrder.compare(fork, upper).let { it < 0 || it == 0 && v.last() == ']' }
        return !(fromLower && toUpper)
    }
    return GradleVersionOrder.compare(v, fork) > 0
}

/** One warning for [module], naming every requester and the version each asks for, highest first (PF-194). */
internal fun newerRequestWarning(module: String, fork: String, asks: Collection<Pair<String, String>>): String {
    val clauses = asks.groupBy({ it.second }, { it.first }).entries
        .sortedWith(compareBy(GradleVersionOrder.reversed()) { it.key })
        .map { (version, requesters) ->
            val names = requesters.distinct().sorted()
            val who = if (names.size == 1) names.single() else names.dropLast(1).joinToString(", ") + " and " + names.last()
            "$who ${if (names.size == 1) "asks" else "ask"} for $module $version"
        }
    val runsOn = if (asks.map { it.first }.distinct().size == 1) "which it runs on" else "which they run on"
    return "~ WARNING: ${clauses.joinToString("; ")}, but framework/lib ships $fork, $runsOn. Upgrade the framework's copy, " +
        "or add \"$module\" to play1 { appManagedLibraries(...) } to keep the application's version."
}

/**
 * Gradle's documented version ordering ("Declaring Versions and Ranges"), which the PF-194 check
 * has to agree with: parts split at . - _ + and between digits and letters; a numeric part ranks
 * above a word; "dev" below every other word and rc < snapshot < final < ga < release < sp above
 * them, without regard to case; an extra numeric part ranks higher, an extra word lower.
 */
internal object GradleVersionOrder : Comparator<String> {
    private val special = listOf("rc", "snapshot", "final", "ga", "release", "sp")

    private fun parts(version: String) = version.split('.', '-', '_', '+')
        .flatMap { Regex("\\d+|\\D+").findAll(it).map { m -> m.value }.toList() }

    private fun rank(word: String) = when (val lower = word.lowercase()) {
        "dev" -> -1
        in special -> 1 + special.indexOf(lower)
        else -> 0
    }

    private fun comparePart(a: String, b: String): Int {
        val numericA = a.all(Char::isDigit)
        val numericB = b.all(Char::isDigit)
        return when {
            numericA && numericB -> a.toBigInteger().compareTo(b.toBigInteger())
            numericA -> 1
            numericB -> -1
            rank(a) != rank(b) -> rank(a).compareTo(rank(b))
            rank(a) == 0 -> a.compareTo(b)
            else -> 0
        }
    }

    override fun compare(a: String, b: String): Int {
        val pa = parts(a)
        val pb = parts(b)
        for (i in 0 until minOf(pa.size, pb.size)) {
            comparePart(pa[i], pb[i]).let { if (it != 0) return it }
        }
        if (pa.size == pb.size) return 0
        val extra = (if (pa.size > pb.size) pa else pb)[minOf(pa.size, pb.size)]
        val longerRanks = if (extra.all(Char::isDigit)) 1 else -1
        return if (pa.size > pb.size) longerRanks else -longerRanks
    }
}

// PF-185: the JDK's AOT cache for an application started through Gradle, relative
// to the application directory. playAotGen writes it; playRun, playStart and
// playRestart use it. Under Gradle's build directory, in a folder of its own for
// the files a training run puts beside it: an application's .gitignore already
// excludes build/, which keeps a file of a hundred megabytes that fits one
// machine out of version control and out of playDist and playBundle, which ship
// what git lists. playPrecompile leaves it alone; `gradle clean` removes it. (A
// bundle keeps its own in the bundle's root: AOT_CACHE in bundle-play.sh.)
internal const val AOT_CACHE = "build/play/aot/app.aot"

// Whether these JVM arguments start Play from precompiled/ and not from sources:
// Server.main takes the property's value "true" and nothing else, and the JVM
// keeps the last -D it is given for a key. Only such a start can use the cache.
internal fun isPrecompiledStart(jvmArgs: List<String>): Boolean =
    jvmArgs.lastOrNull { it == "-Dprecompiled" || it.startsWith("-Dprecompiled=") } == "-Dprecompiled=true"

// -XX:AOTCache for a precompiled start, when playAotGen has left a cache. The
// callers put it ahead of the options from application.conf and the command
// line ([userJvmArgs]), so a second -XX:AOTCache or an -XX:AOTMode=off there
// still decides. Next to the options below the JVM does not pick one, it
// refuses to start, so with one of them present this returns nothing.
//
// A JVM that is given this option, or playAotGen's -XX:AOTCacheOutput, gets a
// classpath of files only, and no other JVM does. The directories on a Gradle
// classpath are conf/ and, through sourceSets.main.runtimeClasspath, Gradle's
// compile output and its copy of conf/. The JVM writes no cache while a
// non-empty directory is on the classpath and accepts one only on the classpath
// it was written with. A precompiled start reads none of the three from there
// (conf/ is found through application.path, as in a bundle since PF-180), but
// a library that looks into conf/ through the system class loader does: so the
// classpath changes only for an application that has asked for a cache, by
// running playAotGen, and that run is where such a library shows.
//
// aot_cache_arg in bundle-play.sh is the same rule for the bundle launcher;
// BundleLauncherTest holds the two to the same answers.
internal fun aotCacheArg(appDir: File, userJvmArgs: List<String>): String? {
    val cache = File(appDir, AOT_CACHE)
    if (!cache.isFile) return null
    val refused = userJvmArgs.any { opt ->
        opt.startsWith("-Xshare:") ||
            opt.startsWith("-XX:SharedArchiveFile=") ||
            opt.startsWith("-XX:SharedClassListFile=") ||
            opt.startsWith("-XX:DumpLoadedClassList=") ||
            opt.startsWith("-XX:AOTCacheOutput=") ||
            opt.startsWith("-XX:AOTConfiguration=") ||
            opt == "-XX:AOTMode=record" ||
            opt == "-XX:AOTMode=create"
    }
    return if (refused) null else "-XX:AOTCache=${cache.absolutePath}"
}

// PF-92: lift conf entries that are JVM-level flags (not in-process config)
// onto the spawned JVM's command line, mirroring the 1.12 Python launcher's
// java_cmd. Without this, conf-declared agents/memory/JMX are silently
// dropped under 1.13.x — e.g. `%test.javaagent.path=bin/jacocoagent.jar`
// fails to attach JaCoCo, producing no coverage data.
//
// Resolution happens here rather than in Play.bootstrap because all four
// shapes are JVM startup flags: by the time the framework parses
// application.conf in-process, the JVM is already up and any agent /
// memory / JMX wiring is locked in.
//
// %<playId>. prefix priority matches Play's runtime config resolution.
// Returns an empty list when conf is missing or no relevant keys are set.
//
// Keys handled (parity with 1.12):
//   - javaagent.path   -> -javaagent:<path>
//   - agentlib         -> -agentlib:<spec>
//   - jvm.memory       -> whitespace-split into discrete JVM args
//   - jmx.port + jmx.hostname (both required) -> JMX agent flags
//   - java.enablePreview=true -> --enable-preview (PF-229; not in 1.12)
//
// The JMX agent demands a login and TLS unless the conf turns them off with
// a literal jmx.authenticate=false / jmx.ssl=false (PF-183). The 1.12
// launcher, and this one before PF-183, hard-coded both off, so jmx.port +
// jmx.hostname always meant an agent anyone who reached the port could
// drive. The files the protections need are named by jmx.password.file,
// jmx.access.file and jmx.ssl.config.file; every key is the JDK's
// com.sun.management.jmxremote.<name> under a shorter name. They have to be
// keys of their own: these flags come after jvm.memory, so a -D given there
// loses to the ones below.
//
// bundle-play.sh's conf_jvm_args is a bash port of this function for the
// bundle launcher; BundleLauncherTest holds the two to the same output.
internal fun confJvmArgs(appDir: File, playId: String): List<String> {
    val confFile = File(appDir, "conf/application.conf")
    if (!confFile.isFile) return emptyList()
    val confText = confFile.readText()
    return buildList {
        confValue(confText, "javaagent.path", playId)?.takeIf { it.isNotBlank() }?.let {
            add("-javaagent:$it")
        }
        confValue(confText, "agentlib", playId)?.takeIf { it.isNotBlank() }?.let {
            add("-agentlib:$it")
        }
        // jvm.memory is a whitespace-separated bag of JVM flags
        // (e.g. "-Xms256M -Xmx2G"); split and add each as a discrete arg.
        // JVM `-Xm*` semantics are last-wins, so a user's -PjvmArgs="-Xmx4G"
        // appended after this naturally overrides the conf value.
        confValue(confText, "jvm.memory", playId)?.takeIf { it.isNotBlank() }?.let { mem ->
            mem.split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { add(it) }
        }
        val jmxPort = confValue(confText, "jmx.port", playId)?.takeIf { it.isNotBlank() }
        val jmxHost = confValue(confText, "jmx.hostname", playId)?.takeIf { it.isNotBlank() }
        if (jmxPort != null && jmxHost != null) {
            fun jmx(name: String) = confValue(confText, "jmx.$name", playId)?.takeIf { it.isNotBlank() }
            // On unless the conf says the word: the JDK reads anything but "true"
            // as off, so passing a typo through would open the agent.
            fun switch(name: String) = if (jmx(name).equals("false", ignoreCase = true)) "false" else "true"
            val ssl = switch("ssl")
            add("-Dcom.sun.management.jmxremote")
            add("-Dcom.sun.management.jmxremote.port=$jmxPort")
            add("-Dcom.sun.management.jmxremote.ssl=$ssl")
            add("-Dcom.sun.management.jmxremote.authenticate=${switch("authenticate")}")
            add("-Dcom.sun.management.jmxremote.local.only=false")
            add("-Dcom.sun.management.jmxremote.host=$jmxHost")
            add("-Djava.rmi.server.hostname=$jmxHost")
            // The RMI registry is a second listener; left plain it would hand
            // out the connector stub unencrypted, so it follows jmx.ssl.
            add("-Dcom.sun.management.jmxremote.registry.ssl=$ssl")
            // Files, not values: a keystore password or a credential given as
            // a -D would be readable in `ps`.
            for (name in listOf("ssl.config.file", "password.file", "access.file")) {
                jmx(name)?.let { add("-Dcom.sun.management.jmxremote.$name=$it") }
            }
        }
        // PF-229: the classes of an application that sets it are compiled with --enable-preview,
        // and the JVM loads such a class only when it was started with the flag too.
        if (enablesPreview(confValue(confText, PREVIEW_KEY, playId))) add(ENABLE_PREVIEW)
    }
}

// PF-229: the application.conf key that compiles the application with --enable-preview and
// starts its JVMs with it: ApplicationCompiler.PREVIEW_KEY in the framework, conf_jvm_args in
// bundle-play.sh. Only the word true, in any case, turns it on; Play refuses anything but true
// or false when it compiles, so a typo stops the application rather than starting it without.
internal const val PREVIEW_KEY = "java.enablePreview"
internal const val ENABLE_PREVIEW = "--enable-preview"

internal fun enablesPreview(value: String?): Boolean = value?.trim().equals("true", ignoreCase = true)

// PF-230: the system property that has play.test.PlayTestSession start the application in a JVM
// of Gradle's test task, before the JUnit Platform loads the first test class.
internal const val START_APPLICATION_PROPERTY = "play.test.startApplication"

// PF-264: the system property that names the directory of the queue the test JVMs share
// (play.test.TestQueue), and Jupiter's engine, which play.test.QueueTestEngine runs itself and
// the task therefore leaves out.
internal const val TEST_QUEUE_PROPERTY = "play.test.queue"
internal const val JUPITER_ENGINE = "junit-jupiter"

/** PF-264: whether the framework jar has the test queue's engine, which frameworks before it lack. */
internal fun hasTestQueueEngine(frameworkJar: File): Boolean =
    java.util.zip.ZipFile(frameworkJar).use { it.getEntry("play/test/QueueTestEngine.class") != null }

/**
 * PF-267: the test queue's directory in Gradle's project cache directory, under the project's
 * path, so that two applications of one build keep a queue each, as each kept one in its build/.
 */
internal fun testQueueDir(projectCacheDir: File, projectPath: String): File =
    File(projectCacheDir, (listOf("play") + projectPath.split(':').filter { it.isNotEmpty() } + "test-queue").joinToString("/"))

/**
 * PF-264: readies the test queue's directory for a run of the test task. The classes' times that
 * the last run recorded in run/done go into `durations`, where the next run's JVMs read which
 * classes take longest, and run/ goes, so that a JVM of this run counts only this run's JVMs and
 * classes. A run that failed or was stopped still recorded the classes it finished. PF-267: the
 * queue an earlier plugin kept in build/, [old], is merged in beneath the newer times and goes.
 */
internal fun prepareTestQueue(dir: File, old: File) {
    val times = sortedMapOf<String, String>()
    for (queue in listOf(old, dir)) {
        readQueueTimes(File(queue, "durations"), times)
        File(queue, "run/done").listFiles()?.forEach { readQueueTimes(it, times) }
    }
    dir.mkdirs()
    if (times.isNotEmpty()) File(dir, "durations").writeText(times.entries.joinToString("") { "${it.key}\t${it.value}\n" })
    for (gone in listOf(File(dir, "run"), old)) {
        if (gone.exists() && !gone.deleteRecursively()) throw GradleException("Cannot empty the test queue's directory $gone")
    }
}

/** The `<class>\t<millis>` lines of a test queue's file, into [times]; none when it is missing. */
private fun readQueueTimes(file: File, times: MutableMap<String, String>) {
    if (!file.isFile) return
    file.forEachLine { line ->
        val tab = line.indexOf('\t')
        if (tab > 0) times[line.substring(0, tab)] = line.substring(tab + 1).trim()
    }
}

/**
 * PF-267: the line that ends a run of the test task, saying how many of the run's classes, those
 * its JVMs published in run/classes, had a time in the history the run took them by. A run
 * without one takes its classes in name order, which a CI log should show. Null when no JVM
 * published a class: a framework from before PF-264 has no queue.
 */
internal fun testQueueSummary(dir: File, shownAs: String): String? {
    val classes = File(dir, "run/classes").listFiles { file -> !file.name.startsWith(".") }
        ?.mapNotNull { file -> file.useLines { it.firstOrNull() } }?.toSet().orEmpty()
    if (classes.isEmpty()) return null
    val times = mutableMapOf<String, String>()
    readQueueTimes(File(dir, "durations"), times)
    return "Test queue: ${classes.count { it in times }} of ${classes.size} classes had a recorded time ($shownAs)"
}

/** PF-267: logs [testQueueSummary] once the run's root suite ends, whether its tests passed or not. */
internal class TestQueueSummary(private val dir: File, private val shownAs: String) : TestListener {
    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
        if (suite.parent == null) testQueueSummary(dir, shownAs)?.let { Logging.getLogger(TestQueueSummary::class.java).lifecycle(it) }
    }
}

// PF-230: how many JVMs Gradle's test task runs the application's tests in, unless
// play1 { testJvms } or -PtestJvms says otherwise. Provisional, from a synthetic suite of 24
// classes on 14 cores: playAutotest's lanes 14-16 s at 0.9-1.1 GB peak RSS, one JVM 15.5 s at
// 0.5-0.7 GB, two 9.5-9.7 s at 1.1-1.3 GB, four 8.1-8.6 s at 1.9-2.5 GB, eight no faster. Two
// take about the lanes' memory and beat their time; the measurement on a real suite decides.
internal const val DEFAULT_TEST_JVMS = 2

// Read the env-var name from `application.secret=${VARNAME}`. Returns
// PLAY_SECRET when the conf is missing or the line uses an unparseable form
// (the framework rejects literals — only `${VAR}` placeholders are valid).
private fun readSecretVarName(appConf: File): String {
    if (!appConf.isFile) return "PLAY_SECRET"
    val pattern = Regex("""^\s*application\.secret\s*=\s*\$\{([^}:]+)\}\s*$""")
    appConf.readLines().forEach { line ->
        val stripped = line.trimStart()
        if (stripped.startsWith("#") || stripped.startsWith("!")) return@forEach
        pattern.matchEntire(line.trimEnd())?.let { return it.groupValues[1] }
    }
    return "PLAY_SECRET"
}

private fun generateSecret(): String {
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    val rng = SecureRandom()
    return buildString(64) {
        repeat(64) { append(alphabet[rng.nextInt(alphabet.length)]) }
    }
}

// Test commands (playTest, playAutotest) run hermetically and don't care about
// a stable secret value across runs. If the secret variable named by
// application.conf isn't already provided (via certs/.env or the host env),
// synthesize a fresh one so a fresh checkout can run tests without first
// running `play secret`. Returns (varName, freshSecret) when generation
// occurred, or null when the env already provides it.
private fun ensureTestSecret(appDir: File, dotenv: Map<String, String>): Pair<String, String>? {
    val varName = readSecretVarName(File(appDir, "conf/application.conf"))
    if (dotenv.containsKey(varName)) return null
    if (!System.getenv(varName).isNullOrEmpty()) return null
    return varName to generateSecret()
}

/**
 * PF-184: the environment of the JVM a JavaExec or a Test task forks. certs/.env fills in only
 * what the host environment leaves undefined: `environment` starts out as the build's own, so a
 * key already in it -- even one set to "" -- is the host's. A test-mode JVM (playTest,
 * playPrecompile, Gradle's test task) whose secret variable neither defines gets an ephemeral
 * one, so that the tests run on a fresh checkout without `play secret` first; the framework
 * rejects literal secrets and demands a `${VAR}` placeholder.
 *
 * Called from a doFirst, when the task runs (PF-230). `environment` is then the environment of
 * the build that runs it, whereas a change made to it while the build is configured has Gradle
 * store the whole map in the configuration cache entry, and a build that reuses the entry starts
 * the JVM with the host environment of the build that stored it.
 */
private fun applyLaunchEnvironment(options: ProcessForkOptions, appDir: File, testMode: Boolean, logger: Logger) {
    val dotenv = loadDotEnv(File(appDir, "certs/.env"))
    dotenv.forEach { (k, v) ->
        if (k !in options.environment) options.environment(k, v)
    }
    if (testMode) {
        ensureTestSecret(appDir, dotenv)?.let { (varName, secret) ->
            options.environment(varName, secret)
            logger.lifecycle("~ Generated ephemeral $varName for this test run")
        }
    }
}

/**
 * PF-230: the maximum heap of a JVM of Gradle's test task, which [confArgs] (confJvmArgs) start,
 * as HotSpot sizes it before aligning the value: the last -Xmx or -XX:MaxHeapSize as given, else
 * -XX:MaxRAMPercentage of -XX:MaxRAM or of [physicalMemory], 25% unless set, and without either
 * flag of at most MaxRAM's default, 128 GB. Gradle passes -Xmx512m to a test JVM whose task names
 * no heap, after every other option, so the task has to name this one.
 */
internal fun testJvmMaxHeap(confArgs: List<String>, physicalMemory: Long): String {
    confArgs.lastOrNull { it.startsWith("-Xmx") || it.startsWith(MAX_HEAP_SIZE) }?.let {
        return it.removePrefix("-Xmx").removePrefix(MAX_HEAP_SIZE)
    }
    fun last(prefix: String) = confArgs.lastOrNull { it.startsWith(prefix) }?.removePrefix(prefix)
    val maxRam = last("-XX:MaxRAM=")?.let(::jvmSizeInBytes)
    val percent = last("-XX:MaxRAMPercentage=")?.toDoubleOrNull()
    val memory = maxRam ?: if (percent == null) minOf(physicalMemory, 128L shl 30) else physicalMemory
    return "${(memory * (percent ?: 25.0) / 100 / (1L shl 20)).toLong()}m"
}

private const val MAX_HEAP_SIZE = "-XX:MaxHeapSize="

/** A size as a JVM option takes it: a number of bytes, or of k, m, g or t. */
private fun jvmSizeInBytes(value: String): Long? {
    val match = Regex("(\\d+)([kKmMgGtT]?)").matchEntire(value.trim()) ?: return null
    val shift = when (match.groupValues[2].lowercase()) {
        "k" -> 10
        "m" -> 20
        "g" -> 30
        "t" -> 40
        else -> 0
    }
    return match.groupValues[1].toLong() shl shift
}

/**
 * Resolution order: -Ppid-file=<value>, then application.pidFile in
 * conf/application.conf, then "server.pid". Absolute paths are used as-is;
 * relative paths resolve against the app directory.
 */
private fun resolvePidFile(appDir: File, override: String?): File {
    val name = override?.takeIf { it.isNotBlank() }
        ?: run {
            val configFile = File(appDir, "conf/application.conf")
            if (configFile.isFile) activeValue(configFile.readText(), "application.pidFile") else null
        }
        ?: "server.pid"
    val f = File(name)
    return if (f.isAbsolute) f else File(appDir, name)
}

// PF-169: the SPA build is a registered task, not a call from inside playDist's
// and playBundle's actions. Gradle's run-each-task-at-most-once rule applies to
// the task graph; a helper invoked from an action body is invisible to it, so
// `gradle playDist playBundle` used to run a full Nuxt production build twice.
// As a dependency of both it runs once, and dependsOn ordering guarantees
// public/spa/ exists before either packaging action walks it.
@DisableCachingByDefault(because = "Runs an external pnpm build whose real inputs extend outside frontend/ (see PF-169); not modelled as declared inputs/outputs")
abstract class PlayFrontendSpaTask : DefaultTask() {
    @get:Internal
    abstract val projectDir: DirectoryProperty

    /**
     * The pnpm command, "pnpm" unless set. PnpmSyncTaskTest sets a stub's absolute path: the
     * JDK looks a bare command up on the PATH its JVM started with, which a TestKit build's
     * environment cannot change.
     */
    @get:Internal
    abstract val pnpm: Property<String>

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun buildSpa() {
        buildFrontendAndCopySpa(projectDir.get().asFile, execOps, logger, pnpm.get(), temporaryDir)
    }
}

// PF-207: pnpm 12 records itself in pnpm-lock.yaml (packageManagerDependencies), so a pin moved
// by hand fails the next `pnpm install --frozen-lockfile`. The sync therefore always runs
// pnpm install after writing the pin, and the developer commits the two files together.
@DisableCachingByDefault(because = "Rewrites frontend/package.json and runs pnpm install")
abstract class PlayPnpmSyncTask : DefaultTask() {
    @get:Internal
    abstract val projectDir: DirectoryProperty

    /** The pnpm command, as on [PlayFrontendSpaTask.pnpm]. */
    @get:Internal
    abstract val pnpm: Property<String>

    @get:Inject
    abstract val execOps: ExecOperations

    @TaskAction
    fun sync() {
        val frontendDir = File(projectDir.get().asFile, "frontend")
        val packageJson = File(frontendDir, "package.json")
        if (!packageJson.isFile) {
            throw GradleException(
                "This application has no ${packageJson.absolutePath}: playPnpmSync pins the pnpm of a Nuxt frontend, and there is none to pin."
            )
        }
        val version = frameworkPnpmVersion()
        val before = packageJson.readText()
        val after = withPnpmPin(before, version)
        if (after == before) {
            logger.lifecycle("~ ${packageJson.absolutePath} already pins pnpm $version")
        } else {
            packageJson.writeText(after)
            logger.lifecycle("~ Pinned pnpm $version in ${packageJson.absolutePath} (was ${pnpmPin(before) ?: "unpinned"})")
        }
        requirePnpm(frontendDir, execOps, pnpm.get())
        logger.lifecycle("~ Running pnpm install in ${frontendDir.absolutePath}")
        execOps.exec {
            commandLine(pnpm.get(), "install")
            workingDir = frontendDir
        }
        logger.lifecycle("~ Commit frontend/package.json and frontend/pnpm-lock.yaml together")
    }
}

// PF-207: the pnpm version this framework release builds frontends with, the packageManager pin
// of resources/nuxt-skel/package.json. The plugin jar carries that file (build.gradle.kts), and
// Renovate bumps the pin, which /renovate gates with a scratch build of the skel.
internal fun frameworkPnpmVersion(): String {
    val skel = PlayPnpmSyncTask::class.java.getResource("/play/gradle/nuxt-skel-package.json")
        ?: error("the play1 plugin jar carries no play/gradle/nuxt-skel-package.json")
    return pnpmVersionOf(pnpmPin(skel.readText()))
        ?: error("the framework's nuxt-skel package.json pins no pnpm version")
}

private val PACKAGE_MANAGER = Regex("\"packageManager\"\\s*:\\s*\"([^\"]*)\"")

// The packageManager value of a package.json as written ("pnpm@12.21.0", perhaps with a +sha512
// hash), or null when it has none.
internal fun pnpmPin(packageJson: String): String? = PACKAGE_MANAGER.find(packageJson)?.groupValues?.get(1)

// The pnpm version a packageManager value names, without its hash; null for another package
// manager, or no value.
internal fun pnpmVersionOf(pin: String?): String? =
    pin?.takeIf { it.startsWith("pnpm@") }?.removePrefix("pnpm@")?.substringBefore('+')

// [packageJson] with its packageManager set to pnpm@[version] and every other byte kept. A
// missing field goes in as the first property, indented and terminated like the one after it.
internal fun withPnpmPin(packageJson: String, version: String): String {
    val pin = "pnpm@$version"
    PACKAGE_MANAGER.find(packageJson)?.let { return packageJson.replaceRange(it.groups[1]!!.range, pin) }
    val open = Regex("\\{(\\r?\\n)([ \\t]*)").find(packageJson)
        ?: throw GradleException("package.json does not start its properties on a line of their own; add \"packageManager\": \"$pin\" to it by hand")
    val (newline, indent) = open.destructured
    return packageJson.replaceRange(open.range, "{$newline$indent\"packageManager\": \"$pin\",$newline$indent")
}

// PF-216: an application's Gradle wrapper follows the framework's, the fork's own
// gradle/wrapper/gradle-wrapper.properties. The plugin jar carries it, with the wrapper jar and the
// gradlew scripts (build.gradle.kts), so an application follows the release it builds against.
// The fork keeps its own wrapper current with the right checksum. An application's Renovate runner,
// which has no framework and so cannot run ./gradlew, moved only distributionUrl, and the wrapper
// checks the checksum only when it downloads (an application's 9.8.2 and 9.9.1 bumps).
internal const val WRAPPER_PROPERTIES = "gradle/wrapper/gradle-wrapper.properties"

private const val DISTRIBUTION_URL = "distributionUrl"
private const val DISTRIBUTION_SHA256 = "distributionSha256Sum"

/** The distribution a wrapper names, and the checksum it checks that distribution against when it downloads it. */
internal data class WrapperDistribution(val url: String?, val sha256: String?)

internal fun wrapperDistributionOf(properties: String): WrapperDistribution =
    loadProperties(properties).let { WrapperDistribution(it.getProperty(DISTRIBUTION_URL), it.getProperty(DISTRIBUTION_SHA256)) }

private fun loadProperties(text: String) = java.util.Properties().apply { load(java.io.StringReader(text)) }

// One of the wrapper files the plugin jar carries, as bytes.
private fun frameworkWrapperFile(name: String): ByteArray =
    (PlayGradleSyncTask::class.java.getResource("/play/gradle/wrapper/$name")
        ?: error("the play1 plugin jar carries no play/gradle/wrapper/$name")).readBytes()

// ISO 8859-1, the encoding of a properties file, which also keeps every byte as it was.
internal fun frameworkWrapperProperties(): String = String(frameworkWrapperFile("gradle-wrapper.properties"), Charsets.ISO_8859_1)

internal fun frameworkGradleDistribution(): WrapperDistribution =
    wrapperDistributionOf(frameworkWrapperProperties()).also {
        check(it.url != null && it.sha256 != null) { "the framework's gradle-wrapper.properties names no distribution or no checksum" }
    }

// PF-216: one warning per build while the application's wrapper names another distribution, or
// the framework's with another checksum or none. A warning only, by decision, as for pnpm: the
// build goes on with the application's own wrapper. The file is read through the providers API so
// that the configuration cache records it as an input: a changed wrapper reconfigures, and that
// build warns, as PF-194's warnings do. An application without a wrapper hears nothing.
private fun warnOnAnotherGradleWrapper(project: Project) {
    val file = project.rootProject.layout.projectDirectory.file(WRAPPER_PROPERTIES)
    val properties = project.providers.fileContents(file).asText.orNull ?: return
    gradleWrapperWarning(wrapperDistributionOf(properties), frameworkGradleDistribution())?.let { project.logger.warn(it) }
}

internal fun gradleWrapperWarning(app: WrapperDistribution, framework: WrapperDistribution): String? {
    if (app == framework) return null
    return "~ WARNING: $WRAPPER_PROPERTIES names ${distributionText(app)}, but this framework release builds with " +
        "${distributionText(framework)}. Run `play gradle-sync` (gradle playGradleSync) to move the wrapper, then commit " +
        "gradle/wrapper/, gradlew and gradlew.bat together."
}

private fun distributionText(d: WrapperDistribution) =
    "${d.url ?: "no distributionUrl"} (${d.sha256?.let { "distributionSha256Sum $it" } ?: "no distributionSha256Sum"})"

// [appProperties] with the framework's distributionUrl and distributionSha256Sum lines, as the
// framework's file writes them, in place of its own, and every other line as it was. A missing
// checksum goes in just above distributionUrl, where Gradle's wrapper task writes it; a file that
// names no distribution gets both at its end. The result is read back, so that a layout this
// cannot rewrite line by line (a value continued onto the next line) fails instead of corrupting it.
internal fun withFrameworkDistribution(appProperties: String, frameworkProperties: String): String {
    val newline = if ("\r\n" in appProperties) "\r\n" else "\n"
    val frameworkLines = frameworkProperties.lines()
    val urlLine = frameworkLines.single { propertyKey(it) == DISTRIBUTION_URL }
    val sumLine = frameworkLines.single { propertyKey(it) == DISTRIBUTION_SHA256 }

    val lines = appProperties.split(newline)
    val hasUrl = lines.any { propertyKey(it) == DISTRIBUTION_URL }
    val hasSum = lines.any { propertyKey(it) == DISTRIBUTION_SHA256 }
    val result = mutableListOf<String>()
    var sumMissing = !hasSum
    for (line in lines) {
        when (propertyKey(line)) {
            DISTRIBUTION_SHA256 -> result += sumLine
            DISTRIBUTION_URL -> {
                if (sumMissing) result += sumLine
                sumMissing = false
                result += urlLine
            }
            else -> result += line
        }
    }
    if (!hasUrl) {
        val tail = if (hasSum) listOf(urlLine) else listOf(sumLine, urlLine)
        // Before the empty string a final line terminator leaves, or terminated after the last line.
        if (result.last() == "") result.addAll(result.size - 1, tail) else result.addAll(tail + "")
    }
    val rewritten = result.joinToString(newline)

    fun others(text: String) = loadProperties(text).apply { remove(DISTRIBUTION_URL); remove(DISTRIBUTION_SHA256) }
    if (wrapperDistributionOf(rewritten) != wrapperDistributionOf(frameworkProperties) || others(rewritten) != others(appProperties)) {
        throw GradleException(
            "$WRAPPER_PROPERTIES cannot be rewritten line by line; set these two lines in it by hand:\n$sumLine\n$urlLine"
        )
    }
    return rewritten
}

// The key of a properties line, or null for a blank line or a comment. Only the two keys above are
// looked for, and neither holds a character that a properties file would need escaped.
private fun propertyKey(line: String): String? =
    Regex("^[ \\t\\f]*([^=:\\s]+)").find(line)?.groupValues?.get(1)?.takeUnless { it.startsWith("#") || it.startsWith("!") }

// PF-216: moves the application's wrapper to the framework's, as Gradle's own wrapper task does with
// --gradle-version and --gradle-distribution-sha256-sum, with two differences. The jar and scripts
// are the framework's, the ones playNewApp gives a new application, not those of the Gradle running
// the task (which is why Gradle has its wrapper task run twice). And the wrapper's other properties
// stay as they were. A missing wrapper is written whole. The files are written in place, as the
// wrapper task writes them, since the Gradle that runs this was started from them.
@DisableCachingByDefault(because = "Rewrites the application's Gradle wrapper")
abstract class PlayGradleSyncTask : DefaultTask() {
    /** The root project's directory, which holds gradlew and gradle/wrapper/. */
    @get:Internal
    abstract val rootDir: DirectoryProperty

    @TaskAction
    fun sync() {
        val root = rootDir.get().asFile
        val propertiesFile = File(root, WRAPPER_PROPERTIES)
        val frameworkProperties = frameworkWrapperProperties()
        val framework = wrapperDistributionOf(frameworkProperties)
        if (!propertiesFile.isFile) {
            propertiesFile.parentFile.mkdirs()
            propertiesFile.writeText(frameworkProperties, Charsets.ISO_8859_1)
            logger.lifecycle("~ Wrote ${propertiesFile.absolutePath}, naming ${distributionText(framework)}")
        } else {
            val before = propertiesFile.readText(Charsets.ISO_8859_1)
            val after = withFrameworkDistribution(before, frameworkProperties)
            if (after == before) {
                logger.lifecycle("~ ${propertiesFile.absolutePath} already names ${distributionText(framework)}")
            } else {
                propertiesFile.writeText(after, Charsets.ISO_8859_1)
                logger.lifecycle("~ Moved ${propertiesFile.absolutePath} to ${distributionText(framework)}; it named ${distributionText(wrapperDistributionOf(before))}")
            }
        }
        listOf(
            "gradle-wrapper.jar" to "gradle/wrapper/gradle-wrapper.jar",
            "gradlew" to "gradlew",
            "gradlew.bat" to "gradlew.bat",
        ).forEach { (name, target) -> File(root, target).writeBytes(frameworkWrapperFile(name)) }
        File(root, "gradlew").setExecutable(true)
        logger.lifecycle("~ Wrote the framework's gradle-wrapper.jar, gradlew and gradlew.bat")
        logger.lifecycle("~ Commit gradle/wrapper/, gradlew and gradlew.bat together")
    }
}

// Probe for pnpm. Without a pre-flight check the user gets a cryptic
// "Cannot run program 'pnpm'" from ProcessBuilder; we'd rather fail
// with an actionable message naming the tool and where to install it.
//
// The message reports the PATH *this process* sees, because the common failure is
// not a missing pnpm at all: a Gradle daemon keeps the environment of the client
// that started it, so a daemon started before pnpm was added to PATH keeps failing
// here while `which pnpm` in the developer's shell answers happily. Saying only
// "not found on PATH" sends them looking for an installation problem they do not
// have. Printing the PATH makes the mismatch self-evident, and `--stop` is the fix.
private fun requirePnpm(frontendDir: File, execOps: ExecOperations, pnpm: String) {
    try {
        execOps.exec {
            commandLine(pnpm, "--version")
            workingDir = frontendDir
            standardOutput = ByteArrayOutputStream()
            errorOutput = ByteArrayOutputStream()
        }
    } catch (e: Exception) {
        throw GradleException(
            """
            Could not run pnpm, but ${frontendDir.absolutePath} is a Nuxt frontend.

            Cause: ${e.message}

            If pnpm works in your shell, this is most likely a stale Gradle daemon: a daemon
            inherits the environment of whichever client started it, so a PATH change made
            afterwards never reaches it. Stop the daemons and retry:

                ./gradlew --stop

            Otherwise install pnpm: https://pnpm.io/installation
            (or remove the frontend directory if this app no longer has one).

            PATH as this build sees it:
                ${System.getenv("PATH") ?: "<unset>"}
            """.trimIndent(),
            e,
        )
    }
}

// Build the Nuxt frontend if one is present at the project root. Runs pnpm install, then, for
// a single-page app, pnpm run generate and a copy of frontend/.output/public/ to public/spa/;
// for a frontend whose config sets ssr: true (PF-210), pnpm run build, which leaves Nuxt's
// server at frontend/.output. Invoked by the playFrontendSpa task, which playDist and
// playBundle depend on so the dist-shaped artifacts include the frontend build alongside the
// precompiled Java classes. Returns true if a frontend was found and built.
private fun buildFrontendAndCopySpa(
    projDir: File,
    execOps: ExecOperations,
    logger: Logger,
    pnpm: String,
    scratchDir: File,
): Boolean {
    val frontendDir = File(projDir, "frontend")
    if (!frontendDir.isDirectory) return false

    // PF-207: the application's pnpm follows the framework's. A warning only: packaging goes on
    // with the application's own pin, and playPnpmSync moves it together with pnpm-lock.yaml.
    val packageJson = File(frontendDir, "package.json")
    if (packageJson.isFile) {
        val pin = pnpmPin(packageJson.readText())
        val framework = frameworkPnpmVersion()
        if (pnpmVersionOf(pin) != framework) {
            logger.warn(
                "~ WARNING: frontend/package.json pins ${pin?.let { "\"$it\"" } ?: "no pnpm"}, but this framework " +
                    "release builds frontends with pnpm $framework. Run `play pnpm-sync` (gradle playPnpmSync) " +
                    "to move the pin and refresh pnpm-lock.yaml, then commit both."
            )
        }
    }

    requirePnpm(frontendDir, execOps, pnpm)

    // Always install. Warm-cache pnpm install is sub-second; skipping when
    // node_modules/ already exists creates a footgun where editing
    // package.json and running play dist ships a stale SPA with no warning.
    logger.lifecycle("~ Running pnpm install in ${frontendDir.absolutePath}")
    execOps.exec {
        commandLine(pnpm, "install")
        workingDir = frontendDir
    }

    val spaDest = File(projDir, "public/spa")
    val mode = nuxtSsrMode(frontendDir, execOps, pnpm, scratchDir)
    if (mode.ssr && mode.explicit) {
        // PF-210: Nuxt's server, not static files. It stays at frontend/.output, which playDist
        // and playBundle ship, and never goes under public/, which Play serves as static files.
        logger.lifecycle("~ frontend/nuxt.config sets ssr: true: building Nuxt's server (pnpm run build)")
        execOps.exec {
            commandLine(pnpm, "run", "build")
            workingDir = frontendDir
        }
        val server = frontendServerEntry(projDir)
        if (!server.isFile) {
            throw GradleException("pnpm run build did not produce ${server.absolutePath}: is the frontend's build script `nuxt build`?")
        }
        // A public/spa left by an earlier static build would ship beside the server.
        if (spaDest.exists()) spaDest.deleteRecursively()
        // PF-212: how the launchers run it, and the Node it needs, ship with the server.
        val output = server.parentFile.parentFile
        PlayFrontendSpaTask::class.java.getResourceAsStream("/play/gradle/play1-server.mjs")!!.use { input ->
            File(output, "play1-server.mjs").outputStream().use { input.copyTo(it) }
        }
        File(output, "play1.json").writeText("{\"node\": ${mode.node?.let { "\"$it\"" } ?: "null"}}\n")
        logger.lifecycle("~ Nuxt's server is at ${output.absolutePath} (needs Node ${mode.node ?: "of an unknown version"})")
        return true
    }
    if (mode.ssr) {
        logger.lifecycle("~ frontend/nuxt.config does not set ssr, so this builds the static site; set ssr: true to ship Nuxt's server")
    }

    logger.lifecycle("~ Running pnpm run generate in ${frontendDir.absolutePath}")
    execOps.exec {
        commandLine(pnpm, "run", "generate")
        workingDir = frontendDir
    }

    val spaSource = File(frontendDir, ".output/public")
    if (!spaSource.isDirectory) {
        throw GradleException("nuxi generate did not produce ${spaSource.absolutePath}")
    }
    if (spaDest.exists()) spaDest.deleteRecursively()
    spaSource.copyRecursively(spaDest)
    logger.lifecycle("~ Copied SPA build to ${spaDest.absolutePath}")
    return true
}

// PF-210: whether the frontend renders on Nuxt's server, as Nuxt itself resolves its config.
// The mode check is nuxt-ssr-mode.mjs in this jar, run from the frontend after pnpm install, so
// it reaches the application's own nuxt. Through `pnpm exec node` (PF-214), which finds node as
// `pnpm run generate` and `pnpm run build` do, on the build's PATH: a bare `node` from here
// would be looked up on the PATH the Gradle daemon started with, so a daemon started before
// Node was on PATH failed the check of every frontend, single-page apps included.
internal data class NuxtSsrMode(val ssr: Boolean, val explicit: Boolean, val node: String? = null)

private fun nuxtSsrMode(frontendDir: File, execOps: ExecOperations, pnpm: String, scratchDir: File): NuxtSsrMode {
    val script = File(scratchDir, "nuxt-ssr-mode.mjs")
    PlayFrontendSpaTask::class.java.getResourceAsStream("/play/gradle/nuxt-ssr-mode.mjs")!!.use { input ->
        script.outputStream().use { input.copyTo(it) }
    }
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val result = execOps.exec {
        commandLine(pnpm, "exec", "node", script.absolutePath, frontendDir.absolutePath)
        workingDir = frontendDir
        standardOutput = out
        errorOutput = err
        isIgnoreExitValue = true
    }
    if (result.exitValue != 0) {
        throw GradleException(
            "Could not read frontend/nuxt.config with Nuxt's config loader (pnpm exec node exited ${result.exitValue}):\n" +
                err.toString(Charsets.UTF_8).trim()
        )
    }
    return parseNuxtSsrMode(out.toString(Charsets.UTF_8))
        ?: throw GradleException("Nuxt's config loader printed no mode line:\n${out.toString(Charsets.UTF_8).trim()}")
}

// The mode line nuxt-ssr-mode.mjs prints, which is its last JSON line: a config, a .env or a
// layer can make the loader print lines of its own first.
internal fun parseNuxtSsrMode(stdout: String): NuxtSsrMode? {
    val line = stdout.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") && it.contains("\"ssr\"") } ?: return null
    fun flag(name: String) = Regex("\"$name\"\\s*:\\s*true").containsMatchIn(line)
    val node = Regex("\"node\"\\s*:\\s*\"([^\"]*)\"").find(line)?.groupValues?.get(1)
    return NuxtSsrMode(ssr = flag("ssr"), explicit = flag("explicit"), node = node)
}

// PF-210: Nuxt's server entry point after an SSR build. Its presence is what tells packaging,
// the launchers and the Gradle start tasks that the application runs Nuxt's server: a static
// `nuxt generate` leaves no server/ under .output.
internal fun frontendServerEntry(projDir: File): File = File(projDir, "frontend/.output/server/index.mjs")

// The build outputs playDist and playBundle force into their zips, which an application's
// .gitignore normally hides from `git ls-files`: precompiled/, public/spa/, and Nuxt's server
// at frontend/.output for an SSR frontend (PF-210). A static build's frontend/.output is left
// out, because public/spa already holds its pages.
internal fun forcedBuildOutputRoots(projDir: File): List<File> {
    val roots = mutableListOf(File(projDir, "precompiled"), File(projDir, "public/spa"))
    if (frontendServerEntry(projDir).isFile) roots += File(projDir, "frontend/.output")
    return roots.filter { it.isDirectory }
}

// ---- PF-213: Nuxt's server beside Play, for the Gradle start tasks ------------------------
//
// The rules of bundle-play.sh (PF-212), whose functions these mirror -- frontend_preflight,
// frontend_env, wait_for_play, stop_frontend_pid: change the two together. One rule is the
// Gradle side's own: only a PROD start runs Nuxt's server. A working copy that has made an SSR
// build still develops under `pnpm dev`, which wants port 3000 as well.

internal fun frontendStartScript(appDir: File): File = File(appDir, "frontend/.output/play1-server.mjs")

/** server.pid -> server.frontend.pid, beside Play's, so -Ppid-file instances keep theirs apart. */
internal fun frontendPidFile(pidFile: File): File = File(pidFile.parentFile, pidFile.name.removeSuffix(".pid") + ".frontend.pid")

internal fun frontendStopFile(frontendPid: File): File = File(frontendPid.parentFile, frontendPid.name + ".stop")

/**
 * PF-259: the stop file Nuxt's server is started with and stopped through: [frontendPid]'s, where
 * a stop goes through it ([throughFile], on Windows, where no signal reaches node.exe). Elsewhere
 * none, and it is stopped with the SIGTERM Nitro handles, so that only its own user or root can
 * stop it: a stop file can be made by anyone who may create a file in the pid file's folder.
 * bundle-play.sh decides alike (WINDOWS_JVM).
 */
internal fun frontendStopFileFor(frontendPid: File, throughFile: Boolean = stopsThroughFile()): File? =
    if (throughFile) frontendStopFile(frontendPid) else null

/** Whether a start runs Nuxt's server: the application holds one (an SSR build) and the start is in PROD mode. */
internal fun runsFrontendServer(appDir: File, playId: String): Boolean {
    if (!frontendServerEntry(appDir).isFile) return false
    val config = File(appDir, "conf/application.conf").takeIf { it.isFile }?.readText() ?: ""
    return confValue(config, "application.mode", playId)?.trim().equals("prod", ignoreCase = true)
}

internal const val FRONTEND_DEV_NOTE =
    "~ frontend/.output holds Nuxt's server, but this is a DEV start: run the frontend with `cd frontend && pnpm dev`"

/** Where Play listens and where Nuxt's server is to, and the environment it gets on top of certs/.env. */
internal data class FrontendLaunch(val playHost: String, val playPort: Int, val address: String, val env: Map<String, String>)

internal fun frontendLaunch(appDir: File, playId: String, httpPort: Int?, stopFile: File?): FrontendLaunch {
    val config = File(appDir, "conf/application.conf").takeIf { it.isFile }?.readText() ?: ""
    fun conf(key: String) = confValue(config, key, playId)?.trim()?.takeIf { it.isNotEmpty() }
    val playPort = httpPort ?: conf("http.port")?.toIntOrNull() ?: 9000
    val playHost = conf("http.address") ?: "127.0.0.1"
    val port = conf("frontend.port") ?: "3000"
    val host = conf("frontend.host") ?: "127.0.0.1"
    return FrontendLaunch(
        playHost, playPort, "$host:$port",
        buildMap {
            put("NITRO_PORT", port)
            put("NITRO_HOST", host)
            put("NUXT_PLAY_BACKEND_URL", "http://$playHost:$playPort")
            // PF-259: on Windows only (frontendStopFileFor)
            stopFile?.let { put("PLAY1_STOP_FILE", it.absolutePath) }
        },
    )
}

/** Fail before anything starts when Nuxt's server cannot run here: its start script and a Node it accepts. */
internal fun frontendPreflight(appDir: File, node: String) {
    val script = frontendStartScript(appDir)
    val requirement = File(appDir, "frontend/.output/play1.json")
    if (!script.isFile || !requirement.isFile) {
        throw GradleException("${appDir.absolutePath}/frontend/.output holds Nuxt's server but not play1-server.mjs; build it again (play dist, or gradle playFrontendSpa)")
    }
    val needs = Regex("\"node\"\\s*:\\s*\"([^\"]*)\"").find(requirement.readText())?.groupValues?.get(1)
    val check = try {
        ProcessBuilder(node, script.absolutePath, "--check").directory(appDir).redirectErrorStream(true).start()
    } catch (e: IOException) {
        throw GradleException(
            "This application runs Nuxt's server, which needs Node${needs?.let { " $it" } ?: ""}, and '$node' could not be run " +
                "(${e.message}). Install Node, or name one with PLAY_NODE."
        )
    }
    val out = check.inputStream.bufferedReader().readText().trim()
    if (check.waitFor() != 0) throw GradleException(out.ifEmpty { "$node ${script.absolutePath} --check failed" })
}

/**
 * Wait until Play listens on [host]:[port]: the first page Nuxt's server renders fetches from it.
 * False when Play exits first ([alive]); after [timeoutSeconds] (PLAY_FRONTEND_WAIT) Nuxt's
 * server starts anyway, with a warning.
 */
internal fun waitForPlay(alive: () -> Boolean, host: String, port: Int, timeoutSeconds: Long, logger: Logger): Boolean {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
    while (true) {
        if (runCatching { Socket().use { it.connect(InetSocketAddress(host, port), 500) } }.isSuccess) return true
        if (!alive()) return false
        if (System.nanoTime() - deadline >= 0) {
            logger.warn("~ WARNING: Play was not listening on $host:$port after ${timeoutSeconds}s (PLAY_FRONTEND_WAIT); starting Nuxt's server anyway")
            return true
        }
        Thread.sleep(200)
    }
}

internal fun frontendWaitSeconds(value: String): Long =
    value.trim().toLongOrNull()?.takeIf { it >= 0 } ?: throw GradleException("PLAY_FRONTEND_WAIT is a number of seconds, not '$value'")

/** Start Nuxt's server, its output appended to logs/frontend.out. Play's certs/.env entries apply, the host's win. */
internal fun spawnFrontend(appDir: File, node: String, launch: FrontendLaunch): Process {
    val output = File(appDir, "logs/frontend.out").apply { parentFile.mkdirs() }
    val pb = ProcessBuilder(node, frontendStartScript(appDir).absolutePath)
        .directory(appDir)
        .redirectOutput(ProcessBuilder.Redirect.appendTo(output))
        .redirectErrorStream(true)
    loadDotEnv(File(appDir, "certs/.env")).forEach { (k, v) -> pb.environment().putIfAbsent(k, v) }
    pb.environment().putAll(launch.env)
    return pb.start()
}

/**
 * The second half of a start: Play ([play]) is up, so wait for it to listen and start Nuxt's
 * server, recording its pid in [frontendPid].
 */
internal fun startFrontend(appDir: File, node: String, playId: String, httpPort: Int?, frontendPid: File, play: ProcessHandle, waitSeconds: Long, logger: Logger) {
    val launch = frontendLaunch(appDir, playId, httpPort, frontendStopFileFor(frontendPid))
    logger.lifecycle("~ Waiting for Play on ${launch.playHost}:${launch.playPort} before starting Nuxt's server")
    if (!waitForPlay({ play.isAlive }, launch.playHost, launch.playPort, waitSeconds, logger)) {
        throw GradleException("Play stopped before it was listening on ${launch.playHost}:${launch.playPort}, so Nuxt's server was not started. See logs/system.out")
    }
    val frontend = spawnFrontend(appDir, node, launch)
    frontendPid.writeText(frontend.pid().toString())
    logger.lifecycle("~ OK, Nuxt's server is started (pid: ${frontend.pid()}) on ${launch.address}, reaching Play at ${launch.env["NUXT_PLAY_BACKEND_URL"]}")
    logger.lifecycle("~ its output (stdout/stderr) -> ${File(appDir, "logs/frontend.out").absolutePath}")
}

/**
 * Stop Nuxt's server and wait for it, as playStop waits for Play: through [stopFile] when it was
 * started with one ([frontendStopFileFor], on Windows), otherwise with destroy(), the SIGTERM
 * Nitro handles. After [waitSeconds] it gets destroy(): a terminate on Windows, a second SIGTERM
 * elsewhere. False when it is still running after that.
 */
internal fun stopFrontendProcess(handle: ProcessHandle, stopFile: File?, waitSeconds: Long = stopWaitSeconds()): Boolean {
    if (stopFile != null) stopFile.writeText("") else handle.destroy()
    var gone = awaitExit(handle, TimeUnit.SECONDS.toMillis(waitSeconds))
    if (!gone) {
        handle.destroy()
        gone = awaitExit(handle, 5_000)
    }
    stopFile?.delete()
    return gone
}

/** What [stopFrontendProcess] sent a Nuxt's server that is still running after it. */
internal fun frontendStopsSent(stopFile: File?): String =
    if (stopFile != null) "its stop file and a forced terminate" else "two SIGTERMs"

/** The first half of a stop: Nuxt's server, when its pid file says it was started. */
internal fun stopFrontend(frontendPid: File, logger: Logger) {
    if (!frontendPid.exists()) return
    val pid = frontendPid.readText().trim().toLongOrNull()
    val handle = pid?.let { ProcessHandle.of(it).orElse(null) }?.takeIf { it.isAlive }
    when {
        handle == null -> {
            logger.lifecycle("~ Nuxt's server was not running (pid $pid not found); removing stale pid file")
            frontendPid.delete()
            frontendStopFile(frontendPid).delete()
        }
        stopFrontendProcess(handle, frontendStopFileFor(frontendPid)) -> {
            frontendPid.delete()
            logger.lifecycle("~ OK, Nuxt's server is stopped")
        }
        else -> logger.lifecycle("~ Nuxt's server (pid $pid) is still running after ${frontendStopsSent(frontendStopFileFor(frontendPid))}; leaving its pid file")
    }
}

/** The pid of the Nuxt's server [frontendPid] records, when that process is alive. */
internal fun runningFrontendPid(frontendPid: File): Long? =
    frontendPid.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()?.takeIf { ProcessHandle.of(it).map { h -> h.isAlive }.orElse(false) }

/**
 * Nuxt's server beside a foreground playRun. A build service, so that a run ending in a
 * failure or a cancellation stops it as well: Gradle closes the service when the build ends.
 * The run's own Play process is not reachable from here, so the wait for it to listen ends
 * only by the timeout, or when the service is closed.
 */
abstract class NuxtServerService : BuildService<BuildServiceParameters.None>, AutoCloseable {
    @Volatile private var process: Process? = null
    @Volatile private var stopFile: File? = null
    @Volatile private var watcher: Thread? = null

    internal fun startAfterPlay(appDir: File, node: String, launch: FrontendLaunch, waitSeconds: Long, logger: Logger) {
        stopFile = launch.env["PLAY1_STOP_FILE"]?.let(::File)
        watcher = Thread.ofPlatform().daemon().name("play1-nuxt-server").start {
            try {
                if (!waitForPlay({ true }, launch.playHost, launch.playPort, waitSeconds, logger)) return@start
                val started = spawnFrontend(appDir, node, launch)
                process = started
                logger.lifecycle("~ Nuxt's server (pid ${started.pid()}) on ${launch.address}, reaching Play at ${launch.env["NUXT_PLAY_BACKEND_URL"]}; its output -> logs/frontend.out")
            } catch (e: InterruptedException) {
                // the run ended before Play listened
            }
        }
    }

    internal fun stop(logger: Logger) {
        watcher?.let { it.interrupt(); it.join(5_000) }
        watcher = null
        val running = process ?: return
        process = null
        if (stopFrontendProcess(running.toHandle(), stopFile)) logger.lifecycle("~ OK, Nuxt's server is stopped")
        else logger.lifecycle("~ Nuxt's server (pid ${running.pid()}) is still running after ${frontendStopsSent(stopFile)}")
    }

    override fun close() {
        watcher?.interrupt()
        process?.let { stopFrontendProcess(it.toHandle(), stopFile) }
        process = null
    }
}

// Copy a file into a ZipFileSystem path, preserving POSIX permissions. Used
// by playDist and playBundle to build zips where the source file's
// executable bit (e.g. on shell scripts) survives the round-trip. Plain
// java.util.zip.ZipOutputStream has no public setter for external
// attributes; ZipFileSystem with enablePosixFileAttributes does.
// A bundle or dist carries the application's precompiled classes as one jar, which the
// framework reads in place of the precompiled/java tree (PrecompiledJar.PATH there). The
// tree is what play precompile writes and what an application run from its working copy
// uses; the jar is made for the artifact only and never written into precompiled/.
internal const val PRECOMPILED_JAR = "precompiled/classes.jar"
private const val PRECOMPILED_TREE = "precompiled/java/"

// Every entry gets this one time, so the same classes give the same jar whenever it is built.
private val PRECOMPILED_JAR_ENTRY_TIME = LocalDateTime.of(1980, 2, 1, 0, 0)

/**
 * Writes [classes] (entry name to file) as that jar. Sorted by name and stored rather than
 * deflated: the framework reads every entry at each start, and the artifact around the jar
 * is compressed already.
 */
internal fun writePrecompiledJar(out: OutputStream, classes: Map<String, File>) {
    ZipOutputStream(out).use { jar ->
        for ((name, file) in classes.toSortedMap()) {
            val bytes = file.readBytes()
            val entry = ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                compressedSize = bytes.size.toLong()
                crc = CRC32().apply { update(bytes) }.value
                setTimeLocal(PRECOMPILED_JAR_ENTRY_TIME)
            }
            jar.putNextEntry(entry)
            jar.write(bytes)
            jar.closeEntry()
        }
    }
}

// The jar's place in an artifact: [given] where the build supplies one, else packed from the
// class files of the tree. Called once the artifact's other files are in, so a build step
// that rewrote the tree as a dependency of the packaging task has run by now.
private fun addPrecompiledJar(dest: java.nio.file.Path, given: File?, classes: Map<String, File>) {
    if (given == null && classes.isEmpty()) return
    Files.createDirectories(dest.parent)
    if (given != null) {
        Files.copy(given.toPath(), dest, StandardCopyOption.REPLACE_EXISTING)
    } else {
        Files.newOutputStream(dest).use { writePrecompiledJar(it, classes) }
    }
}

@DisableCachingByDefault(because = "Packs whatever play precompile left in precompiled/java, which is not a declared input")
abstract class PlayPrecompiledJarTask : DefaultTask() {
    @get:Internal
    abstract val projectDir: DirectoryProperty

    @get:OutputFile
    abstract val jar: RegularFileProperty

    @TaskAction
    fun pack() {
        val tree = File(projectDir.get().asFile, PRECOMPILED_TREE)
        val classes = tree.walkTopDown().filter { it.isFile }
            .associateBy { it.relativeTo(tree).path.replace(File.separatorChar, '/') }
        val target = jar.get().asFile
        target.parentFile.mkdirs()
        target.outputStream().use { writePrecompiledJar(it, classes) }
        logger.lifecycle("Precompiled classes packed into ${target.absolutePath} (${classes.size} files)")
    }
}

private fun copyToZipfs(source: java.nio.file.Path, dest: java.nio.file.Path) {
    Files.createDirectories(dest.parent)
    Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING)
    try {
        Files.setPosixFilePermissions(dest, Files.getPosixFilePermissions(source))
    } catch (_: UnsupportedOperationException) {
        // Source FS doesn't expose POSIX permissions (Windows host on NTFS).
        // Zip entry keeps its default mode.
    }
}

// Load the bundled-play launcher script template and substitute the
// framework version. The template is shipped as a plugin resource (under
// src/main/resources/bundle-play.sh) so it can be syntax-checked / linted
// independently of the Kotlin source — embedding 150 lines of bash inside
// a Kotlin string would require escaping every `$` as `${'$'}`.
private fun bundlePlayScript(fwVersion: String): String {
    val resource = Play1Plugin::class.java.classLoader
        .getResource("bundle-play.sh")
        ?: throw IllegalStateException("bundle-play.sh resource not found in plugin classpath")
    return resource.readText().replace("__FW_VERSION__", fwVersion)
}

@DisableCachingByDefault(because = "Spawns the application process as a side effect; produces no cacheable output")
abstract class PlayStartTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val frameworkPath: DirectoryProperty
    @get:Internal abstract val frameworkVersion: Property<String>
    @get:Internal abstract val playId: Property<String>
    @get:Internal abstract val httpPort: Property<Int>
    @get:Internal abstract val httpsPort: Property<Int>
    @get:Internal abstract val playClasspath: ConfigurableFileCollection
    @get:Internal abstract val pidFileOverride: Property<String>
    @get:Internal abstract val extraJvmArgs: Property<String>
    /** PF-213: the Node that runs Nuxt's server (PLAY_NODE, else node), and how long to wait for Play (PLAY_FRONTEND_WAIT). */
    @get:Internal abstract val node: Property<String>
    @get:Internal abstract val frontendWait: Property<String>

    @TaskAction
    fun start() {
        val appDir = applicationPath.get().asFile
        val pidFile = resolvePidFile(appDir, pidFileOverride.orNull)
        if (pidFile.exists()) {
            val existing = pidFile.readText().trim().toLongOrNull()
            if (existing != null && ProcessHandle.of(existing).isPresent) {
                throw GradleException("Oops. ${appDir.absolutePath} is already started (pid:$existing). Stop it first or delete ${pidFile.absolutePath}.")
            }
            logger.lifecycle("~ Removing pid file ${pidFile.absolutePath} for not running pid $existing")
            pidFile.delete()
        }
        // PF-213: before anything starts, whether Nuxt's server can run beside Play.
        val frontendPid = frontendPidFile(pidFile)
        val frontend = runsFrontendServer(appDir, playId.get())
        if (frontend) {
            frontendPreflight(appDir, node.get())
            runningFrontendPid(frontendPid)?.let {
                throw GradleException("Nuxt's server is still running (pid:$it). Stop it first or delete ${frontendPid.absolutePath}.")
            }
            frontendPid.delete()
        } else if (frontendServerEntry(appDir).isFile) {
            logger.lifecycle(FRONTEND_DEV_NOTE)
        }

        val jvmArgsList = extraJvmArgs.orNull
            ?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }
            ?: emptyList()
        val process = spawnPlay(appDir, frameworkPath.get().asFile, frameworkVersion.get(),
            playId.get(), httpPort.orNull, httpsPort.orNull, playClasspath.files, jvmArgsList, stopFile = startStopFile(pidFile))
        pidFile.writeText(process.pid().toString())
        logger.lifecycle("~ OK, ${appDir.absolutePath} is started")
        outputBanner(appDir, playId.get()).forEach { logger.lifecycle(it) }
        logger.lifecycle("~ pid is ${process.pid()}")
        if (frontend) {
            startFrontend(appDir, node.get(), playId.get(), httpPort.orNull, frontendPid, process.toHandle(), frontendWaitSeconds(frontendWait.get()), logger)
        }
    }
}

/**
 * How long playStop and playRestart wait for the JVM after the SIGTERM, or on Windows the stop
 * file (PF-243): past the jobs drain budget (play.jobs.stop.timeout, default 30s), as
 * bundle-play.sh's stop does (PF-120 / PF-128).
 */
internal const val STOP_WAIT_SECONDS = 35L

/**
 * PF-219: the stop wait to use, [STOP_WAIT_SECONDS] unless PLAY_TEST_STOP_WAIT_SECONDS holds a
 * positive whole number of at most nine digits. That is a test hook, so that the tests of a stop
 * that gives up do not wait 35 s, and not an operator setting: the H2 shutdown fallback is timed
 * to fit inside the 35 s. stop_wait_seconds in bundle-play.sh reads it the same way; keep the two
 * in step. Read when a stop runs, never while the build configures.
 */
internal fun stopWaitSeconds(env: Map<String, String> = System.getenv()): Long =
    env["PLAY_TEST_STOP_WAIT_SECONDS"]
        ?.takeIf { it.length in 1..9 && it.all { c -> c in '0'..'9' } }
        ?.toLong()
        ?.takeIf { it > 0 }
        ?: STOP_WAIT_SECONDS

/**
 * PF-202: wait for [handle] to exit, for at most [timeoutMillis]; false when it is still alive
 * then. `ProcessHandle.onExit()` completes at once only for a child of this JVM. For any other
 * process the JDK checks after 300 ms, then 330 ms, 360 ms and so on, and the Gradle process
 * that stops the application started it only when it is the daemon that ran playStart. So
 * `isAlive` is checked every 20 ms as well, as bundle-play.sh checks (PF-199), while `onExit()`
 * keeps a stop from that daemon as quick as it was.
 */
internal fun awaitExit(handle: ProcessHandle, timeoutMillis: Long): Boolean {
    val exit = handle.onExit()
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    while (true) {
        try {
            exit.get(20, TimeUnit.MILLISECONDS)
            return true
        } catch (e: TimeoutException) {
            if (!handle.isAlive) return true
            if (System.nanoTime() - deadline >= 0) return false
        }
    }
}

/**
 * PF-243: the file a stop writes for the JVM [pidFile] tracks, beside it: server.pid.stop for
 * server.pid. On Windows playStart and playRestart name it to the JVM in -Dplay.stopFile
 * ([startStopFile]), and the JVM (play.server.StopFile) stops as at a SIGTERM once it appears.
 * bundle-play.sh names it alike (PLAY_STOP_FILE).
 */
internal fun playStopFile(pidFile: File): File = File(pidFile.parentFile, pidFile.name + ".stop")

/** PF-243: the system property play.server.StopFile reads the stop file's path from. */
internal const val STOP_FILE_PROPERTY = "play.stopFile"

/**
 * PF-243: whether a stop goes through the stop file: on Windows, where destroy() is
 * TerminateProcess, which runs no shutdown hook. Everywhere else it is a SIGTERM, as before.
 */
internal fun stopsThroughFile(osName: String = System.getProperty("os.name")): Boolean = osName.startsWith("Windows")

/**
 * PF-243: the stop file playStart and playRestart name to the JVM: [pidFile]'s, where a stop
 * goes through it ([throughFile], on Windows), once one left behind is removed, since it would
 * stop the new JVM as soon as it watched. Elsewhere none, so that only a user who may signal the
 * JVM, its own or root, can stop it, as before: a stop file can be made by anyone who may
 * create a file in the pid file's folder. bundle-play.sh's start decides alike (WINDOWS_JVM).
 */
internal fun startStopFile(pidFile: File, throughFile: Boolean = stopsThroughFile()): File? =
    if (throughFile) playStopFile(pidFile).apply { delete() } else null

/** How [stopPlay] left the JVM. */
internal enum class PlayStop {
    /** It exited within the stop wait: its shutdown hook ran. */
    EXITED,
    /** Off Windows: still running after the wait, and left to finish its shutdown. */
    DRAINING,
    /** On Windows: still running after the wait, and terminated. */
    TERMINATED,
    /** On Windows: still running after the wait and a forced terminate. */
    RUNNING,
}

/**
 * Stop the JVM [handle] and wait [waitSeconds] for it to exit. Off Windows with destroy(), a
 * SIGTERM, and a JVM still draining after the wait is left to finish (PF-120); the caller says
 * so, as it did before. On Windows ([throughFile]) by writing [stopFile] (PF-243), since
 * destroy() there terminates the JVM before any shutdown hook runs; a JVM still running after
 * the wait is then terminated, and the line logged here says whether it had taken the stop
 * file: a JVM started by a framework before PF-243 watches none. The file is gone again on return.
 */
internal fun stopPlay(handle: ProcessHandle, stopFile: File, throughFile: Boolean, logger: Logger, waitSeconds: Long = stopWaitSeconds()): PlayStop {
    val pid = handle.pid()
    if (!throughFile) {
        handle.destroy()
        return if (awaitExit(handle, TimeUnit.SECONDS.toMillis(waitSeconds))) PlayStop.EXITED else PlayStop.DRAINING
    }
    stopFile.parentFile?.mkdirs()
    stopFile.writeText("")
    if (awaitExit(handle, TimeUnit.SECONDS.toMillis(waitSeconds))) {
        stopFile.delete()
        return PlayStop.EXITED
    }
    val taken = !stopFile.exists()
    handle.destroyForcibly()
    val gone = awaitExit(handle, 5_000)
    stopFile.delete()
    if (!gone) {
        logger.lifecycle("~ Play (pid $pid) is still running after its stop file and a forced terminate")
        return PlayStop.RUNNING
    }
    if (taken) {
        logger.lifecycle("~ Play (pid $pid) was still stopping ${waitSeconds}s after it took its stop file; terminated it before its shutdown finished")
    } else {
        logger.lifecycle("~ Play (pid $pid) did not take its stop file in ${waitSeconds}s, which a JVM started by an older framework does not watch; terminated it, so no shutdown hook ran")
    }
    return PlayStop.TERMINATED
}

@DisableCachingByDefault(because = "Process lifecycle task (stops the JVM); produces no cacheable output")
abstract class PlayStopTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val pidFileOverride: Property<String>

    @TaskAction
    fun stop() {
        val appDir = applicationPath.get().asFile
        val pidFile = resolvePidFile(appDir, pidFileOverride.orNull)
        // PF-213: Nuxt's server first, while Play still answers what it is rendering.
        stopFrontend(frontendPidFile(pidFile), logger)
        if (!pidFile.exists()) {
            logger.lifecycle("~ ${appDir.absolutePath} is already stopped")
            return
        }
        val pid = pidFile.readText().trim().toLong()
        val handle = ProcessHandle.of(pid).orElse(null)
        val stopFile = playStopFile(pidFile)
        if (handle == null) {
            logger.lifecycle("~ Play was not running (pid $pid not found); removing stale pid file")
            stopFile.delete()
        } else {
            // Wait past the jobs drain budget (play.jobs.stop.timeout, default 30s) so a
            // clean-but-slow shutdown is observed as a real exit rather than tripping a
            // wrapper deadline and surfacing as BUILD FAILED on a successful stop (PF-120).
            val waitSeconds = stopWaitSeconds()
            when (stopPlay(handle, stopFile, stopsThroughFile(), logger, waitSeconds)) {
                PlayStop.EXITED -> {}
                PlayStop.TERMINATED -> {
                    pidFile.delete()
                    logger.lifecycle("~ ${appDir.absolutePath} is stopped, by a forced terminate")
                    return
                }
                // Still running: the pid file keeps status and pid tracking it.
                PlayStop.DRAINING -> {
                    logger.lifecycle("~ SIGTERM sent; process (pid $pid) still draining after ${waitSeconds}s. Leaving it to the OS to reap.")
                    return
                }
                PlayStop.RUNNING -> {
                    logger.lifecycle("~ Leaving its pid file")
                    return
                }
            }
        }
        pidFile.delete()
        logger.lifecycle("~ OK, ${appDir.absolutePath} is stopped")
    }
}

@DisableCachingByDefault(because = "Process lifecycle task (stop + respawn); produces no cacheable output")
abstract class PlayRestartTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val frameworkPath: DirectoryProperty
    @get:Internal abstract val frameworkVersion: Property<String>
    @get:Internal abstract val playId: Property<String>
    @get:Internal abstract val httpPort: Property<Int>
    @get:Internal abstract val httpsPort: Property<Int>
    @get:Internal abstract val playClasspath: ConfigurableFileCollection
    @get:Internal abstract val pidFileOverride: Property<String>
    @get:Internal abstract val extraJvmArgs: Property<String>
    /** PF-213: as on [PlayStartTask]. */
    @get:Internal abstract val node: Property<String>
    @get:Internal abstract val frontendWait: Property<String>

    @TaskAction
    fun restart() {
        val appDir = applicationPath.get().asFile
        val pidFile = resolvePidFile(appDir, pidFileOverride.orNull)
        // PF-213: the check before anything is stopped, then Nuxt's server first, as playStop.
        val frontendPid = frontendPidFile(pidFile)
        val frontend = runsFrontendServer(appDir, playId.get())
        if (frontend) frontendPreflight(appDir, node.get())
        stopFrontend(frontendPid, logger)
        if (!frontend && frontendServerEntry(appDir).isFile) logger.lifecycle(FRONTEND_DEV_NOTE)
        val stopFile = playStopFile(pidFile)
        if (pidFile.exists()) {
            val pid = pidFile.readText().trim().toLongOrNull()
            pidFile.delete()
            if (pid != null) {
                ProcessHandle.of(pid).ifPresent { h ->
                    // Match playStop: wait past the jobs drain budget (default 30s) so a
                    // clean-but-slow shutdown is not reported as BUILD FAILED (PF-120).
                    val waitSeconds = stopWaitSeconds()
                    when (stopPlay(h, stopFile, stopsThroughFile(), logger, waitSeconds)) {
                        PlayStop.EXITED, PlayStop.TERMINATED -> {}
                        PlayStop.DRAINING ->
                            logger.lifecycle("~ Previous process (pid $pid) still draining after ${waitSeconds}s; starting new instance anyway.")
                        PlayStop.RUNNING -> logger.lifecycle("~ Starting the new instance anyway.")
                    }
                }
            }
        } else {
            logger.lifecycle("~ ${appDir.absolutePath} was not started (${pidFile.name} not found); starting fresh")
        }
        val jvmArgsList = extraJvmArgs.orNull
            ?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }
            ?: emptyList()
        val process = spawnPlay(appDir, frameworkPath.get().asFile, frameworkVersion.get(),
            playId.get(), httpPort.orNull, httpsPort.orNull, playClasspath.files, jvmArgsList, stopFile = startStopFile(pidFile))
        pidFile.writeText(process.pid().toString())
        logger.lifecycle("~ OK, ${appDir.absolutePath} is restarted")
        outputBanner(appDir, playId.get()).forEach { logger.lifecycle(it) }
        logger.lifecycle("~ New pid is ${process.pid()}")
        if (frontend) {
            startFrontend(appDir, node.get(), playId.get(), httpPort.orNull, frontendPid, process.toHandle(), frontendWaitSeconds(frontendWait.get()), logger)
        }
    }
}

/**
 * PF-258: the paths playAotGen's training run requests, in order, from aot.training.paths, a
 * comma-separated list, else / as before. A cache holds what the training run loaded and ran, so a
 * path the application answers with its real work trains more than a / that only redirects or is
 * not routed. Each path starts with / and holds no whitespace; anything else fails the task before
 * a JVM is started. bundle-play.sh reads the key alike (aot_training_paths): change the two together.
 */
internal fun trainingPaths(configured: String?): List<String> {
    val paths = (configured ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
    for (path in paths) {
        if (path.any(Char::isWhitespace)) {
            throw GradleException("aot.training.paths: '$path' holds whitespace; give the paths separated by commas")
        }
        if (!path.startsWith("/")) {
            throw GradleException("aot.training.paths: '$path' is not a path: each one starts with /")
        }
    }
    return paths.ifEmpty { listOf("/") }
}

/**
 * PF-185: a training run that leaves the JDK's AOT cache behind, for an application started
 * through Gradle with -Dprecompiled=true: from its working copy or from a `play dist` install.
 * It starts the application for real, with the JVM options playStart would use plus
 * -XX:AOTCacheOutput, waits until it listens, has it serve the training requests (trainingPaths)
 * and stops it: the JVM writes the cache on its way out, and only out of a normal exit.
 *
 * The cache is written beside the one in use and moved over it once complete. Nothing here
 * reads or writes the pid file: that is playStart's, and the instance it tracks may be
 * running. `aot-gen` in bundle-play.sh is the same command for a bundle; keep the two in step.
 */
@DisableCachingByDefault(because = "Starts the application for a training run; the cache it leaves fits this machine's JDK and paths only")
abstract class PlayAotGenTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val frameworkPath: DirectoryProperty
    @get:Internal abstract val frameworkVersion: Property<String>
    @get:Internal abstract val playId: Property<String>
    @get:Internal abstract val httpPort: Property<Int>
    @get:Internal abstract val httpsPort: Property<Int>
    @get:Internal abstract val playClasspath: ConfigurableFileCollection
    @get:Internal abstract val extraJvmArgs: Property<String>
    /** Seconds to wait for the application to listen: PLAY_AOT_TIMEOUT, as for a bundle. */
    @get:Internal abstract val timeoutSeconds: Property<String>

    @TaskAction
    fun train() {
        val appDir = applicationPath.get().asFile
        // A training run cannot be ended gracefully there: Process.destroy() is
        // TerminateProcess, and a JVM ended that way writes no cache.
        if (System.getProperty("os.name").startsWith("Windows")) {
            throw GradleException(
                "play aot-gen is not available on Windows. The JVM writes the AOT cache when it exits " +
                    "normally, and a process started from here can only be ended at once."
            )
        }
        if (!File(appDir, "precompiled/java").isDirectory && !File(appDir, PRECOMPILED_JAR).isFile) {
            throw GradleException(
                "play aot-gen starts the application from its precompiled classes, and " +
                    "${File(appDir, "precompiled").absolutePath} has none. Run `play precompile` first."
            )
        }
        val id = playId.get()
        val confFile = File(appDir, "conf/application.conf")
        val conf = if (confFile.isFile) confFile.readText() else ""

        // The port to wait on: -PhttpPort, else http.port in application.conf, else
        // Play's default. It is also passed on, so the application listens where
        // this task looks whatever the rest of its configuration says.
        val port = httpPort.orNull ?: run {
            val configured = confValue(conf, "http.port", id) ?: "9000"
            configured.takeIf { it.all(Char::isDigit) }?.toIntOrNull() ?: throw GradleException(
                "play aot-gen cannot read a port from http.port=$configured in conf/application.conf. " +
                    "Pass it: play aot-gen --http.port=<port>"
            )
        }
        val host = confValue(conf, "http.address", id) ?: "127.0.0.1"
        val timeout = timeoutSeconds.get().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toLongOrNull()
            ?: throw GradleException("PLAY_AOT_TIMEOUT is a number of seconds, not '${timeoutSeconds.get()}'")
        val paths = trainingPaths(confValue(conf, "aot.training.paths", id))
        if (portOpen(host, port)) {
            throw GradleException(
                "play aot-gen: $host:$port is already in use. The training run starts the application " +
                    "itself: stop the one that is running, or pass --http.port=<free port>."
            )
        }

        val cache = File(appDir, AOT_CACHE)
        cache.parentFile.mkdirs()
        val fresh = File(appDir, "$AOT_CACHE.new")
        // The JVM keeps its recording here until the cache is assembled.
        val recording = File(appDir, "$AOT_CACHE.new.config")
        val out = File(appDir, "logs/aot-gen.out")
        val given = extraJvmArgs.orNull?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: emptyList()
        // The arguments of the start the cache is for. One that already says
        // -Dprecompiled=true is left as it is, so the two command lines differ in
        // the cache option alone.
        val jvmArgsList =
            if (isPrecompiledStart(confJvmArgs(appDir, id) + given)) given else given + "-Dprecompiled=true"

        // Say why there is no cache and show the end of the application's output:
        // the reason is usually there. Without the JVM's own [aot] warnings: an
        // application that gives up while starting still exits normally, so the JVM
        // assembles a cache for that run too and logs a few hundred of them after
        // the error that matters. Its [aot] errors stay.
        fun failed(reason: String): Nothing {
            val tail = if (!out.isFile) emptyList() else out.readLines()
                .filterNot { "[warning][aot" in it || it.startsWith("Picked up JAVA_TOOL_OPTIONS") }
                .takeLast(20)
            throw GradleException(buildString {
                append("play aot-gen: $reason. No cache was kept from this run.")
                if (tail.isNotEmpty()) {
                    append("\nThe last lines of ${out.absolutePath}:\n")
                    append(tail.joinToString("\n"))
                }
            })
        }

        logger.lifecycle("~ Training run for the AOT cache: starting ${appDir.absolutePath} on port $port")
        logger.lifecycle("~ its output (stdout/stderr) -> ${out.absolutePath}")
        val process = spawnPlay(appDir, frameworkPath.get().asFile, frameworkVersion.get(), id, port, httpsPort.orNull,
            playClasspath.files, jvmArgsList, aotOption = "-XX:AOTCacheOutput=${fresh.absolutePath}", output = out)
        try {
            val deadline = System.nanoTime() + timeout * 1_000_000_000L
            while (!portOpen(host, port)) {
                if (!process.isAlive) failed("the application stopped before it was listening on $host:$port")
                if (System.nanoTime() >= deadline) {
                    failed("nothing was listening on $host:$port after ${timeout}s (PLAY_AOT_TIMEOUT)")
                }
                Thread.sleep(200)
            }
            for (path in paths) {
                val status = try {
                    httpGet(host, port, path, timeout)
                } catch (e: java.io.IOException) {
                    failed("the application did not answer GET $path on $host:$port")
                }
                logger.lifecycle("~ GET $path -> $status")
            }

            // No time limit from here on: the shutdown has the application's own, and
            // how long the JVM then takes to assemble the cache depends on its size.
            logger.lifecycle("~ Stopping it; the JVM writes the cache as it exits")
            process.destroy()
            process.waitFor()
            // The JVM assembles the cache in a child process and removes its recording
            // once that has succeeded. A recording still there means the child died
            // part way, and what it wrote is a truncated file, not a cache. The exit
            // status cannot tell the two apart: it is that of the SIGTERM either way.
            if (fresh.length() == 0L || recording.exists()) failed("the JVM exited without completing the cache")
            Files.move(fresh.toPath(), cache.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            // Also when the build is cancelled: a training run that is still up is
            // stopped and waited for, and whatever it was writing goes. A start must
            // never find a partial cache.
            if (process.isAlive) {
                process.destroy()
                process.onExit().join()
            }
            fresh.delete()
            recording.delete()
        }

        logger.lifecycle("~ OK, the AOT cache is at: ${cache.absolutePath} (${cache.length() / 1_048_576} MB)")
        logger.lifecycle("~ A start with -Dprecompiled=true uses it from now on. Generate it again after a JDK update,")
        logger.lifecycle("~ a change of JVM options or of the application's libraries: a cache that no longer fits is ignored.")
    }

    /** Whether something accepts connections on [host]:[port]. */
    private fun portOpen(host: String, port: Int): Boolean = try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 1_000) }
        true
    } catch (e: java.io.IOException) {
        false
    }

    /**
     * GET [path] on [host]:[port], waiting up to [timeout] seconds for the answer. Returns the
     * status line; the body is read to its end, so the request is served before the
     * application is stopped. Any status will do: the request is there to be served.
     */
    private fun httpGet(host: String, port: Int, path: String, timeout: Long): String {
        val address = if (':' in host) "[$host]" else host
        val conn = URI("http://$address:$port$path").toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 5_000
        conn.readTimeout = (timeout * 1_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        try {
            val code = conn.responseCode
            (if (code in 200..399) conn.inputStream else conn.errorStream)?.use { it.readAllBytes() }
            return conn.getHeaderField(0) ?: "HTTP $code"
        } finally {
            conn.disconnect()
        }
    }
}

@DisableCachingByDefault(because = "Diagnostic task that prints the running pid; produces no cacheable output")
abstract class PlayPidTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val pidFileOverride: Property<String>

    @TaskAction
    fun showPid() {
        val pidFile = resolvePidFile(applicationPath.get().asFile, pidFileOverride.orNull)
        if (!pidFile.exists()) {
            logger.lifecycle("~ The application is not running")
            return
        }
        val pid = pidFile.readText().trim()
        logger.lifecycle("~ PID of the running application is $pid")
        // PF-213: and of Nuxt's server, when one runs beside it.
        runningFrontendPid(frontendPidFile(pidFile))?.let { logger.lifecycle("~ PID of Nuxt's server is $it") }
    }
}

@DisableCachingByDefault(because = "Diagnostic task that tails the app's stdout; produces no cacheable output")
abstract class PlayOutTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val pidFileOverride: Property<String>
    @get:Inject abstract val execOps: ExecOperations

    @TaskAction
    fun out() {
        val appDir = applicationPath.get().asFile
        if (!resolvePidFile(appDir, pidFileOverride.orNull).exists()) {
            logger.lifecycle("~ The application is not running")
            return
        }
        val sysOut = File(appDir, "logs/system.out")
        if (!sysOut.exists()) {
            logger.lifecycle("~ ${sysOut.absolutePath} not found")
            return
        }
        execOps.exec {
            commandLine("tail", "-f", sysOut.absolutePath)
            standardInput = System.`in`
        }
    }
}

@DisableCachingByDefault(because = "Diagnostic task that reports running state; produces no cacheable output")
abstract class PlayStatusTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val pidFileOverride: Property<String>
    @get:Internal abstract val httpPort: Property<Int>

    @TaskAction
    fun status() {
        val appDir = applicationPath.get().asFile
        val pidFile = resolvePidFile(appDir, pidFileOverride.orNull)
        playStatus(appDir, pidFile)
        // PF-213: Nuxt's server, for an application that has one or a start that ran one.
        val frontendPid = frontendPidFile(pidFile)
        if (frontendServerEntry(appDir).isFile || frontendPid.exists()) {
            val running = runningFrontendPid(frontendPid)
            logger.lifecycle(if (running != null) "~ Nuxt's server is running (pid $running)" else "~ Nuxt's server is not running")
        }
    }

    private fun playStatus(appDir: File, pidFile: File) {
        if (!pidFile.exists()) {
            logger.lifecycle("~ The application is not running")
            return
        }
        val pid = pidFile.readText().trim().toLongOrNull()
        if (pid == null) {
            logger.lifecycle("~ ${pidFile.absolutePath} is unreadable; the application is likely not running")
            return
        }
        if (!ProcessHandle.of(pid).isPresent) {
            logger.lifecycle("~ Stale pid file ${pidFile.absolutePath}: pid $pid is not running")
            return
        }
        // Process is alive — fetch the JSON dump from /@status. No auth: the
        // endpoint is unauthenticated by design (same posture as /@metrics).
        // Port resolution: -PhttpPort > conf > 9000. The -P override mirrors
        // playStart so users who started on a non-default port can query the
        // same way.
        val configFile = File(appDir, "conf/application.conf")
        val config = if (configFile.isFile) configFile.readText() else ""
        val port = httpPort.orNull
            ?: activeValue(config, "http.port")?.toIntOrNull()
            ?: 9000
        val url = "http://localhost:$port/@status"
        try {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = 5_000
            conn.readTimeout = 10_000
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            logger.lifecycle("~ Application is running (pid $pid). Status from $url:")
            logger.lifecycle("~")
            println(body)
        } catch (e: java.io.IOException) {
            // Pid is alive but the HTTP port isn't reachable — typically means
            // conf's http.port doesn't match the runtime port (e.g. app started
            // with --http.port=<other>). Report what we know without failing.
            logger.lifecycle("~ Application is running (pid $pid) but cannot reach $url: ${e.message}")
        }
    }
}

// [aotOption], when given, is the AOT option to start with: playAotGen's
// -XX:AOTCacheOutput. Otherwise a precompiled start uses the cache if the
// application has one. [output] takes the JVM's stdout and stderr. [stopFile],
// when given, is the file a stop writes for this JVM (PF-243, startStopFile):
// playStart's and playRestart's on Windows, which have a pid file. playAotGen
// has none, and stops its training run with a SIGTERM only.
private fun spawnPlay(
    appDir: File,
    frameworkPath: File,
    frameworkVersion: String,
    playId: String,
    httpPort: Int?,
    httpsPort: Int?,
    classpath: Collection<File>,
    extraJvmArgs: List<String> = emptyList(),
    aotOption: String? = null,
    output: File = File(appDir, "logs/system.out"),
    stopFile: File? = null,
): Process {
    val playJar = File(frameworkPath, "framework/play-$frameworkVersion.jar")
    val confArgs = confJvmArgs(appDir, playId)
    // PF-185: the AOT option this JVM starts with, if any. With one, its classpath
    // is files only; see aotCacheArg.
    val aot = aotOption
        ?: if (isPrecompiledStart(confArgs + extraJvmArgs)) aotCacheArg(appDir, confArgs + extraJvmArgs) else null
    val cmd = buildList {
        add(System.getProperty("java.home") + "/bin/java")
        add("--enable-native-access=ALL-UNNAMED")
        add("-javaagent:${playJar.absolutePath}")
        add("-Dfile.encoding=utf-8")
        add("-Dapplication.path=${appDir.absolutePath}")
        add("-Dplay.id=$playId")
        add("-Dplay.version=$frameworkVersion")
        stopFile?.let { add("-D$STOP_FILE_PROPERTY=${it.absolutePath}") }
        // Ahead of the conf and command-line flags, like the JUL manager below and
        // for the same reason.
        aot?.let { add(it) }
        add(JUL_LOG_MANAGER_ARG)
        add(LOG4J_SHUTDOWN_HOOK_ARG)
        // PF-92: conf-driven JVM flags (javaagent.path, agentlib, jvm.memory,
        // jmx.{port,hostname}) lifted from application.conf with %<playId>.
        // priority. Comes before extraJvmArgs so a user's -PjvmArgs overrides
        // a conf value under JVM last-wins semantics.
        addAll(confArgs)
        // 1.12-style JVM tuning flags (forwarded by the play wrapper via
        // -PjvmArgs); inserted before -classpath so a user-supplied
        // -classpath would override ours, matching `java`'s last-wins.
        addAll(extraJvmArgs)
        add("-classpath")
        add((if (aot != null) classpath.filter { it.isFile } else classpath).joinToString(File.pathSeparator))
        add("play.server.Server")
        if (httpPort != null) add("--http.port=$httpPort")
        if (httpsPort != null) add("--https.port=$httpsPort")
    }
    output.parentFile.mkdirs()
    val pb = ProcessBuilder(cmd)
        .directory(appDir)
        .redirectOutput(output)
        .redirectErrorStream(true)
    loadDotEnv(File(appDir, "certs/.env")).forEach { (k, v) ->
        pb.environment().putIfAbsent(k, v)
    }
    return pb.start()
}

@DisableCachingByDefault(because = "Generates Javadoc by shelling out with execution-time inputs, not declared as cacheable inputs")
abstract class PlayJavadocTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val frameworkPath: DirectoryProperty
    @get:Internal abstract val frameworkVersion: Property<String>
    @get:Internal abstract val modules: ListProperty<String>
    @get:Internal abstract val playClasspath: ConfigurableFileCollection
    @get:Internal abstract val withLinks: Property<Boolean>
    @get:Internal abstract val includeModules: Property<Boolean>

    @get:Inject abstract val execOps: ExecOperations
    @get:Inject abstract val fileSystemOps: FileSystemOperations

    @TaskAction
    fun generate() {
        val appDir = applicationPath.get().asFile
        val outDir = File(appDir, "javadoc")
        fileSystemOps.delete { delete(outDir) }
        outDir.mkdirs()

        val configFile = File(appDir, "conf/application.conf")
        val appName = if (configFile.isFile) {
            activeValue(configFile.readText(), "application.name") ?: "Application"
        } else "Application"

        val sources = mutableListOf<File>()
        listOf(File(appDir, "app"), File(appDir, "src")).forEach { dir ->
            if (dir.isDirectory) collectJavaFiles(dir, sources)
        }
        if (includeModules.getOrElse(false)) {
            val frameworkModulesDir = File(frameworkPath.get().asFile, "modules")
            modules.get().forEach { moduleName ->
                val moduleDir = File(frameworkModulesDir, moduleName)
                if (moduleDir.isDirectory) {
                    listOf(File(moduleDir, "app"), File(moduleDir, "src")).forEach { dir ->
                        if (dir.isDirectory) collectJavaFiles(dir, sources)
                    }
                }
            }
        }
        if (sources.isEmpty()) {
            logger.lifecycle("~ No Java sources found to document")
            return
        }

        val cmd = mutableListOf<String>().apply {
            add(javadocExecutable())
            addAll(listOf("-d", outDir.absolutePath))
            addAll(listOf("-classpath", playClasspath.asPath))
            addAll(listOf("-encoding", "UTF-8", "-charset", "UTF-8"))
            addAll(listOf("--enable-preview", "--source", "25"))
            addAll(listOf("-doctitle", appName))
            addAll(listOf("-header", "<b>$appName</b>"))
            addAll(listOf("-footer", "<b>$appName</b>"))
            if (withLinks.getOrElse(false)) {
                addAll(listOf("-link", "https://docs.oracle.com/en/java/javase/25/docs/api/"))
                addAll(listOf("-link", "https://www.playframework.com/documentation/${frameworkVersion.get()}/api/"))
            }
            addAll(sources.map { it.absolutePath })
        }

        logger.lifecycle("~ Generating Javadoc in ${outDir.absolutePath}...")
        val logsDir = File(appDir, "logs").apply { mkdirs() }
        val outLog = File(logsDir, "javadoc.log")
        val errLog = File(logsDir, "javadoc.err")
        val exitCode = outLog.outputStream().use { sout ->
            errLog.outputStream().use { serr ->
                execOps.exec {
                    commandLine(cmd)
                    standardOutput = sout
                    errorOutput = serr
                    isIgnoreExitValue = true
                }.exitValue
            }
        }

        if (exitCode != 0) {
            throw GradleException("Unable to create Javadocs. See ${errLog.absolutePath} for errors.")
        }
        logger.lifecycle("~ Done! Open ${File(outDir, "overview-tree.html").absolutePath} in your browser.")
    }

    private fun collectJavaFiles(root: File, out: MutableList<File>) {
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".java") }.forEach { out.add(it) }
    }

    private fun javadocExecutable(): String {
        val javaHome = System.getenv("JAVA_HOME")
        if (!javaHome.isNullOrBlank()) {
            return File(javaHome, "bin/javadoc").absolutePath
        }
        val home = System.getProperty("java.home")
        val candidate = File(home, "bin/javadoc")
        return if (candidate.exists()) candidate.absolutePath else "javadoc"
    }
}

@DisableCachingByDefault(because = "Packaging task whose inputs are resolved at execution time from the framework install and project tree, not declared as cacheable inputs")
abstract class PlayBundleTask : DefaultTask() {
    @get:Internal abstract val projectDir: DirectoryProperty
    @get:Internal abstract val projectName: Property<String>
    @get:Internal abstract val frameworkPath: DirectoryProperty
    @get:Internal abstract val frameworkVersion: Property<String>
    /** framework/lib's jars, less those of the libraries the application manages (PF-192). */
    @get:Internal abstract val frameworkLib: ConfigurableFileCollection
    @get:Internal abstract val playClasspath: ConfigurableFileCollection
    @get:OutputFile abstract val outputFile: RegularFileProperty

    /**
     * A jar to ship as the application's precompiled classes, in place of the one this task
     * packs from precompiled/java: the output of a build step that rewrites the classes,
     * ProGuard for one, which takes playPrecompiledJar's jar as its input.
     */
    @get:InputFile
    @get:Optional
    abstract val precompiledJar: RegularFileProperty

    @get:Inject abstract val execOps: ExecOperations

    @TaskAction
    fun bundle() {
        val projDir = projectDir.get().asFile
        val outFile = outputFile.get().asFile
        val appName = projectName.get()
        val fwDir = frameworkPath.get().asFile
        val fwVersion = frameworkVersion.get()

        val frameworkJar = File(fwDir, "framework/play-$fwVersion.jar")
        if (!frameworkJar.isFile) {
            throw GradleException("Framework jar not found at ${frameworkJar.absolutePath}. Did you run `ant jar` in the framework?")
        }
        val frameworkLibJars = frameworkLib.files.filter { it.isFile }.sortedBy { it.name }

        // Same dist-shaped frontend build as playDist: public/spa/ is produced by
        // the shared playFrontendSpa task both packaging tasks depend on.

        // Resolve dep jars: Gradle-resolved minus framework/ + projDir/lib +
        // projDir/modules (those are bundled separately under their respective
        // trees so the .classpath file points at known relative paths).
        val gradleResolvedDeps = playClasspath.files.filter { f ->
            f.isFile && f.name.endsWith(".jar") &&
                !f.absolutePath.startsWith(fwDir.absolutePath) &&
                !f.absolutePath.startsWith(File(projDir, "lib").absolutePath) &&
                !f.absolutePath.startsWith(File(projDir, "modules").absolutePath)
        }.distinctBy { it.name }

        val gradleResolvedNames = gradleResolvedDeps.map { it.name }.toSet()
        val appLibJars = File(projDir, "lib").let { dir ->
            if (dir.isDirectory) {
                dir.walkTopDown().filter { it.isFile && it.name.endsWith(".jar") }
                    .filter { it.name !in gradleResolvedNames }
                    .distinctBy { it.name }
                    .toList()
            } else emptyList()
        }

        // Module lib jars — modules/ is typically untracked (extracted by
        // extractPlayModules at build time), so we explicitly walk and add them.
        val moduleLibJars = mutableListOf<Pair<File, String>>()
        File(projDir, "modules").let { modulesDir ->
            if (modulesDir.isDirectory) {
                modulesDir.listFiles()?.filter { it.isDirectory }?.forEach { moduleDir ->
                    File(moduleDir, "lib").let { libDir ->
                        if (libDir.isDirectory) {
                            libDir.walkTopDown().filter { it.isFile && it.name.endsWith(".jar") }.forEach { jar ->
                                val rel = "modules/${moduleDir.name}/lib/${jar.name}"
                                moduleLibJars.add(jar to rel)
                            }
                        }
                    }
                }
            }
        }

        // Module non-jar resources (play.plugins descriptors, public/ assets,
        // conf/) — modules/ is gitignored so the git-based source collection
        // skips it, and these are neither classes nor templates so precompiled/
        // doesn't carry them. Without them a module's plugin never registers at
        // prod startup (getResources("play.plugins") finds nothing) and its
        // static assets 404. Lib jars are handled separately above (excluded here).
        val moduleResourceFiles = mutableListOf<Pair<File, String>>()
        File(projDir, "modules").let { modulesDir ->
            if (modulesDir.isDirectory) {
                modulesDir.walkTopDown()
                    .filter { it.isFile && !it.name.endsWith(".jar") }
                    .forEach { f ->
                        val rel = f.relativeTo(projDir).path.replace(File.separatorChar, '/')
                        moduleResourceFiles.add(f to rel)
                    }
            }
        }

        // Compute classpath entries (relative to bundle root, one per line in
        // .classpath). The bundled `play` script reads this at startup to
        // assemble the runtime classpath.
        //
        // Jars only (PF-180): the JDK will not write an AOT cache while a
        // non-empty directory is on the classpath, and conf/ used to be the
        // first entry here. Play reads conf/ as files, and application
        // resources stay reachable through ApplicationClassloader, which has
        // conf/ on its javaPath. Do not add a directory to this list.
        val classpathEntries = mutableListOf<String>()
        classpathEntries += "framework/play-$fwVersion.jar"
        frameworkLibJars.forEach {
            classpathEntries += "framework/lib/${it.name}"
        }
        // By name, not by path below lib/: step 5 below ships these flattened.
        appLibJars.sortedBy { it.name }.forEach { jar ->
            classpathEntries += "lib/${jar.name}"
        }
        gradleResolvedDeps.sortedBy { it.name }.forEach {
            classpathEntries += "lib/${it.name}"
        }
        moduleLibJars.sortedBy { it.second }.forEach { (_, rel) ->
            classpathEntries += rel
        }

        // Source file list (dist-style):
        //   - git ls-files for source (respects .gitignore everywhere, including
        //     frontend/.gitignore which keeps node_modules/.output out of the zip)
        //   - PLUS explicit walk of precompiled/ and public/spa/ to force-include
        //     build outputs that are typically gitignored
        // We then filter out paths under lib/, modules/, framework/ — those are
        // populated from the explicit jar lists below, so re-walking them via
        // git ls-files would duplicate entries.
        val gitOutput = ByteArrayOutputStream()
        execOps.exec {
            commandLine("git", "ls-files", "--cached", "--others", "--exclude-standard")
            workingDir = projDir
            standardOutput = gitOutput
        }
        val gitFiles = gitOutput.toString(Charsets.UTF_8)
            .lineSequence()
            .filter { it.isNotBlank() }
            .toList()

        val forcedRoots = forcedBuildOutputRoots(projDir)
        val forcedFiles = forcedRoots.flatMap { root ->
            root.walkTopDown()
                .filter { it.isFile }
                .map { it.relativeTo(projDir).path.replace(File.separatorChar, '/') }
                .toList()
        }
        val bundleOwnedPrefixes = listOf("lib/", "modules/", "framework/")
        val sourceFiles = (gitFiles + forcedFiles)
            .distinct()
            .filterNot { rel -> bundleOwnedPrefixes.any { rel.startsWith(it) } }
            .sorted()

        val distignore = projDir.resolve(".distignore")
        val ignorePrefixes = if (distignore.isFile) {
            distignore.readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
        } else emptyList()

        val outRel = outFile.parentFile.relativeTo(projDir).path
        val outRelPrefix = if (outRel.isEmpty()) null else "$outRel/"

        outFile.parentFile.mkdirs()
        if (outFile.exists()) outFile.delete()

        // Write the bundle zip via JDK ZipFileSystem so POSIX perms (executable
        // bit on shell scripts, 0644 vs 0755) survive the round-trip.
        val zipPath = outFile.toPath()
        val env = mapOf("create" to "true", "enablePosixFileAttributes" to "true")
        FileSystems.newFileSystem(zipPath, env).use { zipfs ->
            // 1. Source files (preserve source POSIX perms). The precompiled classes among
            //    them go in as one jar.
            val precompiledClasses = sortedMapOf<String, File>()
            for (relpath in sourceFiles) {
                if (outRelPrefix != null && relpath.startsWith(outRelPrefix)) continue
                if (ignorePrefixes.any { relpath.startsWith(it) }) continue
                val srcFile = projDir.resolve(relpath)
                if (!srcFile.isFile) continue
                if (relpath.startsWith(PRECOMPILED_TREE)) {
                    precompiledClasses[relpath.removePrefix(PRECOMPILED_TREE)] = srcFile
                    continue
                }
                copyToZipfs(srcFile.toPath(), zipfs.getPath("/$appName/$relpath"))
            }
            addPrecompiledJar(zipfs.getPath("/$appName/$PRECOMPILED_JAR"), precompiledJar.orNull?.asFile, precompiledClasses)

            // 2. Framework jar.
            copyToZipfs(frameworkJar.toPath(), zipfs.getPath("/$appName/framework/play-$fwVersion.jar"))

            // 3. Framework lib jars.
            frameworkLibJars.forEach { jar ->
                copyToZipfs(jar.toPath(), zipfs.getPath("/$appName/framework/lib/${jar.name}"))
            }

            // 3b. PF-181: the framework's default messages (validation.*, since.*).
            //     MessagesPlugin reads them from <framework.path>/resources/messages,
            //     and the bundled `play` sets framework.path to this framework/ dir.
            //     Read as a plain file, so it gets no .classpath entry.
            val defaultMessages = File(fwDir, "resources/messages")
            if (defaultMessages.isFile) {
                copyToZipfs(defaultMessages.toPath(), zipfs.getPath("/$appName/framework/resources/messages"))
            }

            // 4. Gradle-resolved deps under lib/.
            gradleResolvedDeps.sortedBy { it.name }.forEach { jar ->
                copyToZipfs(jar.toPath(), zipfs.getPath("/$appName/lib/${jar.name}"))
            }

            // 5. Manually-placed app lib jars (uncommon — clean Gradle apps have none).
            appLibJars.sortedBy { it.name }.forEach { jar ->
                copyToZipfs(jar.toPath(), zipfs.getPath("/$appName/lib/${jar.name}"))
            }

            // 6. Module lib jars (extracted by extractPlayModules; typically
            //    untracked, so source file collection wouldn't include them).
            moduleLibJars.forEach { (jar, rel) ->
                copyToZipfs(jar.toPath(), zipfs.getPath("/$appName/$rel"))
            }

            // 6b. Module non-jar resources (play.plugins descriptors, public/
            //     assets, conf/). Respects .distignore like the source copy above.
            moduleResourceFiles.forEach { (f, rel) ->
                if (ignorePrefixes.any { rel.startsWith(it) }) return@forEach
                copyToZipfs(f.toPath(), zipfs.getPath("/$appName/$rel"))
            }

            // 7. .classpath — one entry per line, used by the bundled `play`
            //    script to assemble the runtime classpath at startup.
            val classpathPath = zipfs.getPath("/$appName/.classpath")
            Files.createDirectories(classpathPath.parent)
            Files.writeString(classpathPath, classpathEntries.joinToString("\n") + "\n")

            // 8. Bundled `play` runtime launcher (executable). Mirrors the dev-
            //    time shim's CLI surface (run/start/stop/restart/status/pid/out)
            //    but dispatches to a direct java exec — no gradle needed at
            //    runtime. Writes to /$appName/play, overriding any user-tracked
            //    file at that path. Marked +x explicitly so unzip preserves it.
            val playPath = zipfs.getPath("/$appName/play")
            Files.createDirectories(playPath.parent)
            Files.writeString(playPath, bundlePlayScript(fwVersion))
            try {
                Files.setPosixFilePermissions(playPath, java.util.EnumSet.of(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                    java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
                    java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                    java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE,
                    java.nio.file.attribute.PosixFilePermission.OTHERS_READ,
                    java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE,
                ))
            } catch (_: UnsupportedOperationException) { /* non-POSIX FS */ }
        }
        logger.lifecycle("Bundle created at ${outFile.absolutePath} (${outFile.length() / 1024 / 1024} MB)")
        logger.lifecycle("~ Self-contained — runtime requires only Java 25+. Unzip and run:")
        logger.lifecycle("~     cd $appName && ./play start --%prod")
    }
}


@DisableCachingByDefault(because = "Diagnostic task that prints resolved module info; produces no cacheable output")
abstract class PlayModulesInfoTask : DefaultTask() {
    @get:Internal abstract val applicationPath: DirectoryProperty
    @get:Internal abstract val frameworkPath: DirectoryProperty
    @get:Internal abstract val playId: Property<String>

    @TaskAction
    fun show() {
        val appDir = applicationPath.get().asFile
        val fwDir = frameworkPath.get().asFile
        val configFile = File(appDir, "conf/application.conf")
        val configText = if (configFile.isFile) configFile.readText() else ""

        val modules = linkedSetOf<File>()

        // 1. dev mode: framework auto-adds docviewer
        val mode = (activeValue(configText, "application.mode") ?: "dev").lowercase()
        if (mode == "dev") {
            val docviewer = File(fwDir, "modules/docviewer")
            if (docviewer.isDirectory) modules.add(docviewer)
        }

        // 2. module.X=path entries from application.conf
        Regex("""^\s*module\.([^=\s]+)\s*=\s*(.+?)\s*$""", RegexOption.MULTILINE)
            .findAll(configText)
            .forEach { match ->
                val raw = match.groupValues[2].trim()
                val resolved = raw.replace("\${play.path}", fwDir.absolutePath)
                val f = if (resolved.startsWith("/")) File(resolved) else File(appDir, resolved)
                if (f.isDirectory) modules.add(f)
            }

        // 3. app's own modules/*
        val localModules = File(appDir, "modules")
        if (localModules.isDirectory) {
            localModules.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name }
                ?.forEach { modules.add(it) }
        }

        // 4. test mode: framework auto-adds testrunner (Play.runningInTestMode matches play.id ~ test|test-?.*)
        if (playId.getOrElse("").startsWith("test")) {
            val testrunner = File(fwDir, "modules/testrunner")
            if (testrunner.isDirectory) modules.add(testrunner)
        }

        if (modules.isEmpty()) {
            logger.lifecycle("~ No modules installed in this application")
        } else {
            logger.lifecycle("~ Application modules are:")
            logger.lifecycle("~ ")
            modules.forEach { logger.lifecycle("~ ${it.absolutePath}") }
        }
    }
}
