package com.kimbox

import android.system.Os
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * 不跟随符号链接的递归删除。
 *
 * Kotlin 的 File.deleteRecursively() 会遍历目录符号链接的目标：usr/ 里若有指向
 * home/ 或工作目录的软链（npm link 之类），链接目标里的用户文件会被一起删掉。
 * 这里用 walkFileTree（默认不 FOLLOW_LINKS），符号链接只删链接本身。
 *
 * 尽力而为语义：deleteIfExists 返回 false 只说明条目已不在，不算失败；
 * 单条删除抛异常不中断遍历（避免留下半删的树），最后汇总成返回值。
 */
internal fun deleteRecursivelyNoFollow(root: File): Boolean {
    val path = root.toPath()
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
    var ok = true
    var failedPath: Path? = null
    var failure: Throwable? = null

    fun recordFailure(file: Path, error: Throwable) {
        ok = false
        if (failure == null) {
            failedPath = file
            failure = error
        }
    }

    fun deleteFile(file: Path): Boolean {
        try {
            Files.deleteIfExists(file)
            return true
        } catch (error: Throwable) {
            if (Files.isSymbolicLink(file)) {
                try {
                    Os.remove(file.toString())
                    return true
                } catch (fallback: Throwable) {
                    error.addSuppressed(fallback)
                }
            }
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return true
            recordFailure(file, error)
            return false
        }
    }

    try {
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                deleteFile(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                if (!deleteFile(file) && failure == null) recordFailure(file, exc)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                try {
                    Files.deleteIfExists(dir)
                } catch (error: Throwable) {
                    if (exc != null) error.addSuppressed(exc)
                    recordFailure(dir, error)
                }
                return FileVisitResult.CONTINUE
            }
        })
    } catch (error: Throwable) {
        recordFailure(path, error)
    }

    if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) ok = false
    if (!ok) {
        android.util.Log.w("kimbox", "recursive cleanup failed at ${failedPath ?: path}", failure)
    }
    return ok
}

/**
 * 先把旧运行时整个改名到 cache，再从原路径消失后尽力清理。
 * 目录内部可能有 root 操作留下的 SELinux 标签异常条目，App 无法逐条删除；
 * 但 files/ 与 cache/ 本身标签正常且位于同一文件系统，改名不需要进入旧目录。
 */
internal fun retireRecursivelyNoFollow(root: File, quarantineParent: File): Boolean {
    val path = root.toPath()
    if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
    quarantineParent.mkdirs()
    val quarantine = File(quarantineParent, "${root.name}.retired-${System.nanoTime()}")
    if (root.renameTo(quarantine)) {
        if (!deleteRecursivelyNoFollow(quarantine)) {
            android.util.Log.w("kimbox", "retired runtime remains in cache at ${quarantine.path}; runtime path is clear")
        }
        return !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
    }
    return deleteRecursivelyNoFollow(root)
}
