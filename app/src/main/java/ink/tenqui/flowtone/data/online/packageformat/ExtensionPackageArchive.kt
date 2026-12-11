package ink.tenqui.flowtone.data.online.packageformat

import ink.tenqui.flowtone.data.online.credential.ExtensionLoginExecutionSpec
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodLimits
import ink.tenqui.flowtone.data.online.credential.ExtensionLoginMethodValidator
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.ZipInputStream

internal data class PreparedExtensionPackage(
    val archive: File,
    val unpackedDirectory: File,
    val descriptor: NormalizedExtensionDescriptor
)

/** Installer 与只读 inspector 共用的唯一包复制、解压和验证流程。 */
internal object ExtensionPackageArchive {
    const val MaxArchiveBytes = 5L * 1024 * 1024
    const val MaxExtractedBytes = 10L * 1024 * 1024
    const val MaxFiles = 64
    const val MaxFileBytes = 2L * 1024 * 1024
    const val MaxMainBytes = 1L * 1024 * 1024

    fun prepare(
        fileName: String,
        source: InputStream,
        workspace: File
    ): PreparedExtensionPackage {
        requireSupportedFileName(fileName)
        workspace.mkdirs()
        val archive = workspace.resolve("package.flowtone")
        copyLimited(source, archive, MaxArchiveBytes)
        return validateArchive(archive, workspace.resolve("unpacked"))
    }

    fun validateArchive(archive: File, unpackedDirectory: File): PreparedExtensionPackage {
        require(archive.isFile && archive.length() <= MaxArchiveBytes) { "扩展包不存在或过大" }
        if (unpackedDirectory.exists()) unpackedDirectory.deleteRecursively()
        unpackedDirectory.mkdirs()
        val extraScriptPaths = extractSafely(archive, unpackedDirectory)
        val manifestFile = unpackedDirectory.resolve("manifest.json")
        val mainFile = unpackedDirectory.resolve("main.js")
        require(manifestFile.isFile) { "扩展包缺少 manifest.json" }
        require(mainFile.isFile) { "扩展包缺少 main.js" }
        require(mainFile.length() <= MaxMainBytes) { "main.js 过大" }
        val descriptor = ExtensionManifestParser.parseNormalized(
            manifestFile.readText(Charsets.UTF_8)
        )
        val declaredScriptEntries = validatePackagedLoginScripts(unpackedDirectory, descriptor)
        extraScriptPaths.forEach { extraScript ->
            require(extraScript in declaredScriptEntries) {
                "扩展包包含未在 loginMethods 中声明的脚本文件：$extraScript"
            }
        }
        return PreparedExtensionPackage(archive, unpackedDirectory, descriptor)
    }

    fun validatePackagedLoginScripts(
        packageDirectory: File,
        descriptor: NormalizedExtensionDescriptor
    ): Set<String> {
        val declaredEntries = linkedSetOf<String>()
        descriptor.loginMethods.forEach { method ->
            val scriptSpec = method.execution as? ExtensionLoginExecutionSpec.Script ?: return@forEach
            resolveVerifiedPackagedScript(packageDirectory, scriptSpec.entry)
            declaredEntries += scriptSpec.entry
        }
        return declaredEntries
    }

    fun resolveVerifiedPackagedScript(packageDirectory: File, entryPath: String): File {
        require(ExtensionLoginMethodValidator.isSafeScriptEntryPath(entryPath)) {
            "登录脚本入口路径非法：$entryPath"
        }
        require(packageDirectory.isDirectory && !Files.isSymbolicLink(packageDirectory.toPath())) {
            "扩展包目录无效"
        }
        val rootCanonical = packageDirectory.canonicalFile.toPath()
        var current = packageDirectory
        for (segment in entryPath.split('/')) {
            current = File(current, segment)
            require(!Files.isSymbolicLink(current.toPath())) {
                "登录脚本路径包含非法符号链接：$entryPath"
            }
        }
        val canonicalTarget = current.canonicalFile
        require(canonicalTarget.toPath().startsWith(rootCanonical)) {
            "登录脚本路径越界：$entryPath"
        }
        require(Files.isRegularFile(current.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "扩展包缺少已声明的登录脚本文件：$entryPath"
        }
        val size = current.length()
        require(size in 1L..MaxMainBytes) {
            "登录脚本文件为空或超过 1 MiB 限制：$entryPath"
        }
        return canonicalTarget
    }

    fun requireSupportedFileName(fileName: String) {
        require(fileName.endsWith(".flowtone", true) || fileName.endsWith(".zip", true)) {
            "不是 Flowtone 扩展包"
        }
    }

    private fun extractSafely(archive: File, destination: File): Set<String> {
        val rootPath = destination.canonicalFile.toPath()
        val paths = mutableSetOf<String>()
        val extraScriptFiles = linkedSetOf<String>()
        var entries = 0
        var total = 0L
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                require(entries <= MaxFiles) { "扩展包文件数量过大" }
                val normalizedName = entry.name.replace('\\', '/')
                require(normalizedName.isNotBlank() && !normalizedName.startsWith('/') && ':' !in normalizedName) {
                    "扩展包包含非法路径"
                }
                require(paths.add(normalizedName)) { "扩展包包含重复路径" }
                val cleanDirName = normalizedName.trimEnd('/')
                val isCoreOrAsset = normalizedName == "manifest.json" || normalizedName == "main.js" ||
                    cleanDirName == "assets" || normalizedName.startsWith("assets/")
                val isCandidateExtraScriptFile = !entry.isDirectory &&
                    !isCoreOrAsset &&
                    ExtensionLoginMethodValidator.isSafeScriptEntryPath(normalizedName)
                val isCandidateScriptDir = entry.isDirectory &&
                    !isCoreOrAsset &&
                    isSafeScriptDirectoryPath(cleanDirName)
                require(isCoreOrAsset || isCandidateExtraScriptFile || isCandidateScriptDir) {
                    "扩展包包含不支持的文件：$normalizedName"
                }
                require(!normalizedName.lowercase().endsWithAny(".dex", ".jar", ".apk", ".so", ".wasm")) {
                    "扩展包包含禁止的可执行文件"
                }
                val target = File(destination, normalizedName).canonicalFile
                require(target.toPath().startsWith(rootPath)) { "扩展包包含越界路径" }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    if (isCandidateExtraScriptFile) {
                        extraScriptFiles += normalizedName
                    }
                    val maxAllowedForEntry = if (isCandidateExtraScriptFile || normalizedName == "main.js") {
                        MaxMainBytes
                    } else {
                        MaxFileBytes
                    }
                    target.parentFile?.mkdirs()
                    target.outputStream().use { output ->
                        val buffer = ByteArray(8192)
                        var fileBytes = 0L
                        while (true) {
                            val read = zip.read(buffer)
                            if (read < 0) break
                            fileBytes += read
                            total += read
                            require(fileBytes <= maxAllowedForEntry) { "扩展包单文件过大" }
                            require(total <= MaxExtractedBytes) { "扩展包解压后过大" }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        return extraScriptFiles
    }

    private fun isSafeScriptDirectoryPath(dirPath: String): Boolean {
        if (dirPath.isEmpty() || '\\' in dirPath || ':' in dirPath || "//" in dirPath) return false
        val segments = dirPath.split('/')
        if (segments.size !in 1 until ExtensionLoginMethodLimits.MaxScriptPathSegments) return false
        val segmentPattern = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*")
        return segments.all { it.isNotEmpty() && it != "." && it != ".." && segmentPattern.matches(it) }
    }

    private fun copyLimited(source: InputStream, target: File, maximum: Long) {
        source.use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(8192)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    require(total <= maximum) { "扩展包超过 5 MiB" }
                    output.write(buffer, 0, read)
                }
            }
        }
    }

    fun replaceAtomically(source: File, target: File) {
        val backup = File(target.parentFile, ".backup-${target.name}-${java.util.UUID.randomUUID()}")
        if (target.exists()) require(target.renameTo(backup)) { "无法暂存旧扩展" }
        try {
            require(source.renameTo(target)) { "无法安装扩展" }
            backup.deleteRecursively()
        } catch (error: Throwable) {
            if (!target.exists() && backup.exists()) backup.renameTo(target)
            throw error
        }
    }
}

private fun String.endsWithAny(vararg suffixes: String): Boolean = suffixes.any(::endsWith)
