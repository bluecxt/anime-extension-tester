package dev.tester.engine

import java.io.File
import java.net.URL
import java.net.URLClassLoader

object ExtensionClassLoader {
    private var customClassLoader: ClassLoader? = null
    var detectedExtensionFqn: String? = null
        private set

    fun init(extraPaths: List<String>, extensionDir: String? = null) {
        val urls = mutableListOf<URL>()

        for (path in extraPaths) {
            val file = File(path)
            if (file.exists()) {
                urls.add(file.toURI().toURL())
            }
        }

        if (extensionDir != null) {
            val rawFile = File(extensionDir).canonicalFile
            val extDirFile = if (rawFile.isFile) rawFile.parentFile else rawFile
            detectedExtensionFqn = parseExtClassFromGradle(rawFile) ?: parseExtClassFromGradle(extDirFile)

            if (extDirFile.exists()) {
                val candidateDirs = mutableListOf(extDirFile)
                extDirFile.listFiles()?.filter { it.isDirectory }?.let { candidateDirs.addAll(it) }

                for (dir in candidateDirs) {
                    val extBuild = File(dir, "build")
                    if (extBuild.exists()) {
                        urls.addAll(classPathEntries(extBuild))
                    }
                }

                // Locate repository root
                var repoRoot: File? = extDirFile
                for (i in 0..4) {
                    if (repoRoot != null && (File(repoRoot, "settings.gradle.kts").exists() || File(repoRoot, "settings.gradle").exists() || File(repoRoot, ".git").exists())) {
                        break
                    }
                    repoRoot = repoRoot?.parentFile
                }

                if (repoRoot != null) {
                    scanBuildDir(File(repoRoot, "core/build"), urls)
                    File(repoRoot, "lib-multisrc").listFiles()?.filter { it.isDirectory }?.forEach { sub ->
                        scanBuildDir(File(sub, "build"), urls)
                    }
                    File(repoRoot, "lib").listFiles()?.filter { it.isDirectory }?.forEach { sub ->
                        scanBuildDir(File(sub, "build"), urls)
                    }
                }
            }
        }

        if (urls.isNotEmpty()) {
            customClassLoader = URLClassLoader(urls.toTypedArray(), Thread.currentThread().contextClassLoader)
        }
    }

    fun loadClass(fqn: String): Class<*> {
        val loader = customClassLoader ?: Thread.currentThread().contextClassLoader
        return Class.forName(fqn, true, loader)
    }

    private fun parseExtClassFromGradle(target: File): String? {
        val gradleFile = if (target.isFile && (target.name == "build.gradle" || target.name == "build.gradle.kts")) {
            target
        } else {
            val f = File(target, "build.gradle")
            val kts = File(target, "build.gradle.kts")
            when {
                f.exists() -> f
                kts.exists() -> kts
                else -> null
            }
        } ?: return null

        val content = gradleFile.readText()
        val match = Regex("""extClass\s*=\s*['"]([^'"]+)['"]""").find(content) ?: return null
        val extClass = match.groupValues[1]

        val moduleDir = gradleFile.parentFile
        val lang = moduleDir.parentFile?.name ?: "fr"
        val modName = moduleDir.name
        val pkg = "eu.kanade.tachiyomi.animeextension.$lang.$modName"

        return if (extClass.startsWith(".")) {
            "$pkg$extClass"
        } else if (extClass.contains(".")) {
            extClass
        } else {
            "$pkg.$extClass"
        }
    }

    private fun scanBuildDir(buildDir: File, urls: MutableList<URL>) {
        if (!buildDir.exists()) return
        urls.addAll(classPathEntries(buildDir))
    }

    /**
     * Class path entries of a module `build` directory, in an order that does not depend on the
     * file system: the debug (or dev) classes first, then the others, then the release ones, and
     * class directories before jars.
     *
     * A module that has been built in several variants keeps every variant under `build`; picking
     * an arbitrary one silently tests a stale build (a release jar can hide the debug classes
     * that were just compiled). The extension sources only need one variant, so stabilise the order
     * instead of relying on directory iteration.
     */
    private fun classPathEntries(buildDir: File): List<URL> = buildDir.walkTopDown()
        .filter { file -> (file.isDirectory && (file.name == "classes" || file.name.contains("bundleLibRuntimeToDir"))) || (file.isFile && file.extension == "jar") }
        .sortedWith(
            compareBy<File> { file ->
                val path = file.invariantSeparatorsPath.lowercase()
                when {
                    path.contains("/release/") -> 2
                    path.contains("/debug/") || path.contains("/dev/") -> 0
                    else -> 1
                }
            }.thenBy { file -> if (file.extension == "jar") 1 else 0 },
        )
        .map { file -> file.toURI().toURL() }
        .toList()
}
