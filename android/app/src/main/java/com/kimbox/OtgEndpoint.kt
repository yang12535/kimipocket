package com.kimbox

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/**
 * 只转交此次实际打开的设备，绝不按总线地址重新打开。每条连接只发送一个字节和一个 FD。
 * 除了应用私有路径，再用内核提供的对端 UID 检查调用者。没有命令解析或反向授权接口。
 */
internal class OtgEndpoint private constructor(
    private val path: File,
    private val owner: LocalSocket,
    private val server: LocalServerSocket,
    private val device: ParcelFileDescriptor,
) : Closeable {
    @Volatile private var closed = false

    companion object {
        fun start(path: File, fd: Int, onFailure: () -> Unit): OtgEndpoint {
            val device = ParcelFileDescriptor.fromFd(fd)
            val owner = LocalSocket()
            var bound = false
            try {
                owner.bind(LocalSocketAddress(path.path, LocalSocketAddress.Namespace.FILESYSTEM))
                bound = true
                Os.chmod(path.path, 384) // 0600
                val server = LocalServerSocket(owner.fileDescriptor)
                val endpoint = OtgEndpoint(path, owner, server, device)
                thread(name = "kimbox-otg", isDaemon = true) { endpoint.serve(onFailure) }
                return endpoint
            } catch (e: Exception) {
                if (bound) path.delete()
                runCatching { owner.close() }
                device.close()
                throw e
            }
        }
    }

    private fun serve(onFailure: () -> Unit) {
        try {
            while (!closed) {
                val peer = server.accept()
                try {
                    peer.use {
                        if (it.peerCredentials.uid != Process.myUid()) return@use
                        it.soTimeout = 1000
                        synchronized(this) {
                            if (closed) return
                            it.setFileDescriptorsForSend(arrayOf(device.fileDescriptor))
                            it.outputStream.write(1)
                        }
                    }
                } catch (_: IOException) {
                    // 接收方提前断开不影响下一次连接。
                }
            }
        } catch (_: Exception) {
            if (!closed) onFailure()
        } finally {
            close()
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        path.delete()
        // 单纯 close 不能保证唤醒另一个线程中阻塞的 accept。
        runCatching { Os.shutdown(owner.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { server.close() }
        runCatching { owner.close() }
        runCatching { device.close() }
    }
}
