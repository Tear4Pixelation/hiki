package io.hiki.app

import java.awt.EventQueue
import java.awt.Frame
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * One desktop app per data directory. Two instances opened the same client databases and settings file: SQLite
 * answered the second writer with "database is locked", thrown on the UI thread, and the app crashed (crash.log,
 * 2026-12-14/15).
 *
 * The first instance holds an OS file lock on `instance.lock` for its whole life (released by the OS when the process
 * ends, also on a crash) and listens on a Unix socket ([socketFileFor]). A later instance finds the lock taken, asks
 * the first over the socket to bring its window to the front, and exits.
 */
internal object SingleInstance {
    private const val LOCK_FILE_NAME = "instance.lock"
    private const val FOCUS_MESSAGE = "focus\n"

    /** Held for the life of the process: a lock that is garbage-collected is released. */
    private var heldLock: FileLock? = null

    /**
     * Whether this process is the instance for [dataDirectory]. False: another instance holds it, and was asked to
     * show its window; the caller exits. When the lock can't be taken for another reason (an unwritable directory),
     * true: running unguarded beats not starting.
     */
    fun claim(dataDirectory: File): Boolean {
        dataDirectory.mkdirs()
        val lockChannel = try {
            FileChannel.open(File(dataDirectory, LOCK_FILE_NAME).toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        } catch (failure: IOException) {
            println("Hiki: could not open the instance lock (${failure.message}); not guarding against a second instance")
            return true
        }
        val lock = try {
            lockChannel.tryLock()
        } catch (overlapping: OverlappingFileLockException) {
            null
        } catch (failure: IOException) {
            println("Hiki: could not take the instance lock (${failure.message}); not guarding against a second instance")
            lockChannel.close()
            return true
        }
        if (lock == null) {
            lockChannel.close()
            askRunningInstanceToFocus(socketFileFor(dataDirectory))
            return false
        }
        heldLock = lock
        listenForFocusRequests(socketFileFor(dataDirectory))
        return true
    }

    /**
     * The focus socket for [dataDirectory]: in `$XDG_RUNTIME_DIR` (short, private to the user, cleared at logout), named
     * by a hash of the data directory, since a Unix socket path may be only about 108 bytes and a data directory can
     * be longer; the data directory itself when there is no runtime directory.
     */
    internal fun socketFileFor(dataDirectory: File): File {
        val runtimeDirectory = System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf(File::isDirectory)
            ?: return File(dataDirectory, "instance.sock")
        val key = Integer.toHexString(dataDirectory.absoluteFile.normalize().path.hashCode())
        return File(runtimeDirectory, "hiki-$key.sock")
    }

    private fun askRunningInstanceToFocus(socketFile: File) {
        try {
            SocketChannel.open(UnixDomainSocketAddress.of(socketFile.toPath())).use { channel ->
                channel.write(ByteBuffer.wrap(FOCUS_MESSAGE.toByteArray()))
            }
            println("Hiki is already running: brought its window to the front")
        } catch (failure: IOException) {
            println("Hiki is already running (could not reach it to show its window: ${failure.message})")
        }
    }

    /** Only the lock holder gets here, so a socket file left behind is a dead instance's and is replaced. */
    private fun listenForFocusRequests(socketFile: File) {
        val server = try {
            Files.deleteIfExists(socketFile.toPath())
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply { bind(UnixDomainSocketAddress.of(socketFile.toPath())) }
        } catch (failure: Exception) {
            // A path too long for a Unix socket, or no support: a second launch then just exits without focusing us.
            println("Hiki: could not listen on ${socketFile.path} (${failure.message}); a second launch won't show this window")
            return
        }
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { server.close(); Files.deleteIfExists(socketFile.toPath()) } })
        Thread({
            while (server.isOpen) {
                val connection = try {
                    server.accept()
                } catch (closed: IOException) {
                    break
                }
                // The message is a courtesy: any connection is a request to show the window.
                connection.use { runCatching { it.read(ByteBuffer.allocate(FOCUS_MESSAGE.length)) } }
                EventQueue.invokeLater(::bringWindowsToFront)
            }
        }, "hiki-single-instance").apply { isDaemon = true }.start()
    }

    /** Both window paths (Compose `Window` on X11, WaylandWindow's JFrame) are AWT frames. */
    private fun bringWindowsToFront() {
        for (frame in Frame.getFrames()) {
            if (!frame.isDisplayable || !frame.isVisible) continue
            if (frame.extendedState and Frame.ICONIFIED != 0) frame.extendedState = frame.extendedState and Frame.ICONIFIED.inv()
            frame.toFront()
            frame.requestFocus()
        }
    }
}
