package dev.gaphunter.freezetriagecompanion.history

import dev.gaphunter.freezetriagecompanion.attribution.PluginIndex
import dev.gaphunter.freezetriagecompanion.attribution.PluginOwner
import dev.gaphunter.freezetriagecompanion.classify.BlockingClass
import dev.gaphunter.freezetriagecompanion.classify.DumpAnalysis
import dev.gaphunter.freezetriagecompanion.classify.FreezeClassifier
import dev.gaphunter.freezetriagecompanion.dump.DumpFrame
import dev.gaphunter.freezetriagecompanion.dump.FreezeFolder
import dev.gaphunter.freezetriagecompanion.dump.ThreadDumpParser
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * One freeze: its folder, the analysis of its dumps and, when the blocking stack runs through a user-installed
 * plugin, that plugin.
 *
 * [analysis] is the most frequent result among the dumps (a long freeze writes several). It is null when the IDE
 * wrote no dump for the freeze.
 */
data class FreezeEntry(
    val folder: FreezeFolder,
    val ideDirectory: String,
    val dumpCount: Int,
    val analysis: DumpAnalysis?,
    val plugin: Pair<DumpFrame, PluginOwner>?,
) {
    val blocking: BlockingClass get() = analysis?.blocking ?: BlockingClass.OTHER
}

object FreezeHistory {

    /**
     * The log folders to read: [currentLog], plus the log folders of other versions of the same IDE when
     * [includeOtherVersions] is set.
     *
     * Windows and Linux keep logs in `<IDE><version>/log` (`IntelliJIdea2026.2/log`); macOS keeps them directly in
     * `Logs/JetBrains/<IDE><version>`. Both layouts are handled.
     */
    fun logDirectories(currentLog: Path, includeOtherVersions: Boolean): List<Path> {
        if (!includeOtherVersions) return listOf(currentLog)
        val nested = currentLog.name == "log"
        val versionDir = (if (nested) currentLog.parent else currentLog) ?: return listOf(currentLog)
        val root = versionDir.parent ?: return listOf(currentLog)
        val product = productOf(versionDir.name)
        if (product.isEmpty()) return listOf(currentLog)
        val siblings = runCatching {
            Files.list(root).use { dirs ->
                dirs.filter { it.isDirectory() && productOf(it.name) == product }
                    .map { if (nested) it.resolve("log") else it }
                    .filter { it.isDirectory() }
                    .sorted()
                    .toList()
            }
        }.getOrDefault(emptyList())
        return (listOf(currentLog) + siblings).distinctBy { it.toAbsolutePath().normalize() }
    }

    /** `IntelliJIdea` for `IntelliJIdea2026.2`; empty when the name carries no version. */
    internal fun productOf(directoryName: String): String {
        val match = Regex("""^(.*?)(\d{4}\.\d+(?:\.\d+)?)$""").matchEntire(directoryName) ?: return ""
        return match.groupValues[1]
    }

    /** Every freeze folder in [logDirectories], newest first. */
    fun findFolders(logDirectories: List<Path>): List<FreezeFolder> =
        logDirectories.flatMap { dir ->
            runCatching {
                Files.list(dir).use { entries ->
                    entries.filter { it.isDirectory() }.toList().mapNotNull { FreezeFolder.parse(it) }
                }
            }.getOrDefault(emptyList())
        }.sortedByDescending { it.started }

    /**
     * Reads and classifies each freeze, then attributes it with the plugins found in [pluginsDir].
     * [checkCanceled] is called between files so a background task can stop early.
     */
    fun load(logDirectories: List<Path>, pluginsDir: Path?, checkCanceled: () -> Unit = {}): List<FreezeEntry> {
        val analyzed = findFolders(logDirectories).map { folder ->
            checkCanceled()
            val analyses = folder.dumpFiles().mapNotNull { file ->
                checkCanceled()
                runCatching { FreezeClassifier.analyze(ThreadDumpParser.parse(file.readText())) }.getOrNull()
            }
            Analyzed(folder, analyses.size, dominant(analyses))
        }
        return attribute(analyzed, pluginsDir, checkCanceled)
    }

    /**
     * Thread dumps opened by hand, saved anywhere: a folder copied from another machine, files attached to an issue,
     * plain `jstack` output. A `.txt` file counts as a dump when its text holds at least one thread with frames; other
     * files in a folder (notes, reports) are skipped. Up to [FreezeFolder.MAX_DUMPS_PER_FREEZE] dumps are read.
     *
     * A folder still named the way the IDE names its freeze folders keeps its start time, build and duration.
     * Returns null when none of [paths] holds a thread dump.
     */
    fun open(paths: List<Path>, pluginsDir: Path?, checkCanceled: () -> Unit = {}): FreezeEntry? {
        val candidates = paths.flatMap { path ->
            if (path.isDirectory()) {
                runCatching { Files.list(path).use { files -> files.filter { it.isRegularFile() && it.name.endsWith(".txt") }.toList() } }
                    .getOrDefault(emptyList())
            } else {
                listOf(path)
            }
        }.sortedWith(FreezeFolder.DUMP_ORDER)
        val dumps = mutableListOf<Path>()
        val analyses = mutableListOf<DumpAnalysis>()
        for (file in candidates) {
            if (dumps.size == FreezeFolder.MAX_DUMPS_PER_FREEZE) break
            checkCanceled()
            if (runCatching { Files.size(file) }.getOrDefault(Long.MAX_VALUE) > MAX_OPENED_FILE_BYTES) continue
            val threads = runCatching { ThreadDumpParser.parse(file.readText()) }.getOrNull() ?: continue
            if (threads.none { it.frames.isNotEmpty() }) continue
            dumps.add(file) // not `+=`: a Path is an Iterable<Path>, so `+=` would add its name segments
            analyses.add(FreezeClassifier.analyze(threads))
        }
        if (dumps.isEmpty()) return null
        val base = paths.singleOrNull()?.takeIf { it.isDirectory() } ?: dumps.first().parent ?: dumps.first()
        val folder = FreezeFolder.parse(base)?.copy(openedFiles = dumps)
            ?: FreezeFolder(base, modified(dumps.first()), "", "", null, null, openedFiles = dumps)
        return attribute(listOf(Analyzed(folder, dumps.size, dominant(analyses))), pluginsDir, checkCanceled).single()
    }

    /** A dump file larger than this is not read: a thread dump of a busy IDE is a few megabytes at most. */
    private const val MAX_OPENED_FILE_BYTES = 64L * 1024 * 1024

    private data class Analyzed(val folder: FreezeFolder, val dumpCount: Int, val analysis: DumpAnalysis?)

    /** Indexes only the packages in the analyzed stacks, then names the user-installed plugin in each one. */
    private fun attribute(analyzed: List<Analyzed>, pluginsDir: Path?, checkCanceled: () -> Unit): List<FreezeEntry> {
        val packages = analyzed.flatMap { it.analysis?.thread?.frames.orEmpty().map { f -> PluginIndex.packageOf(f.method) } }
            .filter { it.isNotEmpty() }.toSet()
        val index = PluginIndex.build(pluginsDir, packages, checkCanceled)
        return analyzed.map { (folder, count, analysis) ->
            val plugin = analysis?.thread?.let { index.firstPluginFrame(it.frames) }
            FreezeEntry(folder, if (folder.isOpened) "" else ideDirectoryOf(folder), count, analysis, plugin)
        }
    }

    private fun modified(file: Path): LocalDateTime =
        runCatching { LocalDateTime.ofInstant(Files.getLastModifiedTime(file).toInstant(), ZoneId.systemDefault()) }
            .getOrDefault(LocalDateTime.now())

    /** The most frequent (blocking class, where) pair; on a tie, the earliest dump. */
    internal fun dominant(analyses: List<DumpAnalysis>): DumpAnalysis? {
        if (analyses.isEmpty()) return null
        val informative = analyses.filter { it.blocking != BlockingClass.IDLE && it.blocking != BlockingClass.OTHER }
            .ifEmpty { analyses }
        val counts = informative.groupingBy { it.blocking to it.where?.method }.eachCount()
        val best = counts.values.max()
        return informative.first { counts[it.blocking to it.where?.method] == best }
    }

    /** `IntelliJIdea2026.2` for a folder in `.../IntelliJIdea2026.2/log/threadDumps-freeze-...`. */
    private fun ideDirectoryOf(folder: FreezeFolder): String {
        val logDir = folder.path.parent ?: return ""
        return (if (logDir.name == "log") logDir.parent else logDir)?.name ?: ""
    }
}
