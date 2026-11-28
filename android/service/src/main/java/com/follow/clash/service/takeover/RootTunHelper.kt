package com.follow.clash.service.takeover

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import com.follow.clash.common.GlobalState
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** The app's end of the protocol in core/roottun: one connection per takeover, JSON lines. */
internal class RootTunHelper private constructor(
    private val process: java.lang.Process,
    private val socket: LocalSocket,
    private val onLost: () -> Unit,
) {
    private val gson = Gson()
    private val nextId = AtomicLong()
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
    private val receivedFds = ConcurrentLinkedQueue<FileDescriptor>()
    private val writeLock = Any()
    private val closing = AtomicBoolean(false)

    private fun startReader() = thread(name = "RootTunHelper", isDaemon = true) {
        val line = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        try {
            val input = socket.inputStream
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                socket.ancillaryFileDescriptors?.let { receivedFds.addAll(it) }
                for (index in 0 until read) {
                    val byte = buffer[index]
                    if (byte == '\n'.code.toByte()) {
                        dispatch(line.toString(Charsets.UTF_8.name()))
                        line.reset()
                    } else {
                        line.write(byte.toInt())
                    }
                }
            }
        } catch (error: IOException) {
            if (!closing.get()) {
                GlobalState.log("Root TUN helper connection failed: $error")
            }
        } finally {
            val lost = IOException("Root TUN helper disconnected")
            pending.values.forEach { it.completeExceptionally(lost) }
            pending.clear()
            if (!closing.get()) {
                onLost()
            }
        }
    }

    private fun dispatch(text: String) {
        val response = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
        val id = response.get("id")?.asLong ?: return
        pending.remove(id)?.complete(response)
    }

    private fun request(method: String, params: Any?, timeoutMillis: Long): JsonObject {
        val id = nextId.incrementAndGet()
        val future = CompletableFuture<JsonObject>()
        pending[id] = future
        val payload = gson.toJson(mapOf("id" to id, "method" to method, "params" to params)) + "\n"
        try {
            synchronized(writeLock) {
                socket.outputStream.write(payload.toByteArray(Charsets.UTF_8))
                socket.outputStream.flush()
            }
            val response = future.get(timeoutMillis, TimeUnit.MILLISECONDS)
            response.get("error")?.takeIf { !it.isJsonNull }?.asString?.let { throw IOException(it) }
            return response
        } catch (error: TimeoutException) {
            throw IOException("Root TUN helper did not answer $method", error)
        } finally {
            pending.remove(id)
        }
    }

    fun start(params: Map<String, Any?>): Int {
        request(METHOD_START, params, START_TIMEOUT_MILLIS)
        val received = generateSequence { receivedFds.poll() }.toList()
        val tun = received.firstOrNull() ?: throw IOException("Root TUN helper sent no descriptor")
        received.drop(1).forEach { runCatching { Os.close(it) } }
        val fd = ParcelFileDescriptor.dup(tun).detachFd()
        Os.close(tun)
        return fd
    }

    fun resolveUid(network: String, source: String): Int = try {
        request(
            METHOD_UID,
            mapOf("network" to network, "source" to source),
            UID_TIMEOUT_MILLIS,
        ).get("result")?.asInt ?: -1
    } catch (_: Exception) {
        -1
    }

    fun close() {
        if (!closing.compareAndSet(false, true)) return
        runCatching { request(METHOD_STOP, null, STOP_TIMEOUT_MILLIS) }
            .onFailure { GlobalState.log("Root TUN helper did not stop cleanly: $it") }
        runCatching { socket.close() }
        if (!process.exitsWithin(STOP_TIMEOUT_MILLIS)) {
            process.destroy()
        }
    }

    companion object {
        private const val EXECUTABLE = "libflclash_roottun.so"
        private const val METHOD_START = "start"
        private const val METHOD_UID = "uid"
        private const val METHOD_STOP = "stop"

        // Long enough for a root manager's first-grant prompt to be answered.
        private const val CONNECT_TIMEOUT_MILLIS = 30_000L
        private const val START_TIMEOUT_MILLIS = 15_000L
        private const val UID_TIMEOUT_MILLIS = 1_000L
        private const val STOP_TIMEOUT_MILLIS = 3_000L
        private const val CLEANUP_TIMEOUT_MILLIS = 15_000L

        // Process.waitFor(timeout) needs API 26.
        private fun java.lang.Process.exitsWithin(millis: Long): Boolean {
            val exited = CountDownLatch(1)
            thread(isDaemon = true) {
                runCatching { waitFor() }
                exited.countDown()
            }
            return exited.await(millis, TimeUnit.MILLISECONDS)
        }

        private fun executable(context: Context): File {
            val file = File(context.applicationInfo.nativeLibraryDir, EXECUTABLE)
            if (!file.canExecute()) {
                throw IOException("This build ships no root TUN helper at ${file.path}")
            }
            return file
        }

        private fun startSu(command: String): java.lang.Process {
            val process = try {
                ProcessBuilder("su").start()
            } catch (error: IOException) {
                throw IOException("Root is not available: $error", error)
            }
            process.outputStream.write("$command\n".toByteArray())
            process.outputStream.flush()
            return process
        }

        private fun drain(process: java.lang.Process) {
            thread(name = "RootTunHelperLog", isDaemon = true) {
                runCatching {
                    process.errorStream.bufferedReader().forEachLine { GlobalState.log("[roottun] $it") }
                }
            }
            thread(name = "RootTunHelperOut", isDaemon = true) {
                runCatching {
                    val sink = ByteArray(1024)
                    while (process.inputStream.read(sink) >= 0) {
                        continue
                    }
                }
            }
        }

        fun launch(context: Context, onLost: () -> Unit): RootTunHelper {
            val path = executable(context).path
            val name = "flclash_roottun_" + ByteArray(8).also(SecureRandom()::nextBytes)
                .joinToString("") { "%02x".format(it) }
            val server = LocalServerSocket(name)
            val process: java.lang.Process
            val socket: LocalSocket
            try {
                process = startSu("exec '$path' serve $name ${Process.myUid()}")
                drain(process)
                socket = accept(server, name, process)
            } finally {
                runCatching { server.close() }
            }
            val credentials = socket.peerCredentials
            if (credentials.uid != 0) {
                runCatching { socket.close() }
                process.destroy()
                val code = runCatching { process.exitValue() }.getOrNull()
                throw IOException(
                    if (code != null) "Root was denied (su exited with $code)"
                    else "The root TUN helper did not connect in time",
                )
            }
            return RootTunHelper(process, socket, onLost).also { it.startReader() }
        }

        // LocalServerSocket.close() does not unblock accept(), so the watchdog connects itself;
        // its own uid then fails the root check above.
        private fun accept(server: LocalServerSocket, name: String, process: java.lang.Process): LocalSocket {
            val accepted = AtomicBoolean(false)
            thread(name = "RootTunHelperWatchdog", isDaemon = true) {
                process.exitsWithin(CONNECT_TIMEOUT_MILLIS)
                if (!accepted.get()) {
                    runCatching {
                        LocalSocket().apply {
                            connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
                            close()
                        }
                    }
                }
            }
            return server.accept().also { accepted.set(true) }
        }

        /** Removes the rules and routes of a helper that died without closing. */
        fun cleanup(context: Context): Boolean = runCatching {
            val process = startSu("exec '${executable(context).path}' cleanup")
            process.outputStream.close()
            drain(process)
            process.exitsWithin(CLEANUP_TIMEOUT_MILLIS) && process.exitValue() == 0
        }.getOrElse { error ->
            GlobalState.log("Unable to clean up root TUN routes: $error")
            false
        }
    }
}
