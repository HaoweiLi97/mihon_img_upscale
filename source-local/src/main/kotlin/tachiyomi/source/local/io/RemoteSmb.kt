package tachiyomi.source.local.io

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.auth.NtlmAuthenticator
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal class RemoteSmb {
    private val client by lazy { createClient(socketTimeoutSeconds = 25) }

    private fun createClient(socketTimeoutSeconds: Long): SMBClient =
        SMBClient(
            SmbConfig.builder()
                .withDialects(
                    SMB2Dialect.SMB_2_0_2,
                    SMB2Dialect.SMB_2_1,
                    SMB2Dialect.SMB_3_0,
                    SMB2Dialect.SMB_3_0_2,
                    SMB2Dialect.SMB_3_1_1,
                )
                .withMultiProtocolNegotiate(false)
                .withAuthenticators(NtlmAuthenticator.Factory())
                .withEncryptData(true)
                .withTimeout(20, TimeUnit.SECONDS)
                .withSoTimeout(socketTimeoutSeconds, TimeUnit.SECONDS)
                .build(),
        )

    fun list(connection: RemoteComicConnection, path: List<String>): List<RemoteComicEntry> =
        SmbResources().use {
            it.share(connection).list(connection.sharePath(path)).map { file ->
                RemoteComicEntry(
                    file.fileName,
                    file.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L,
                    file.lastWriteTime.toEpochMillis(),
                )
            }
        }

    fun open(connection: RemoteComicConnection, path: List<String>): InputStream =
        openFile(connection, path) { file, resources ->
            object : FilterInputStream(file.inputStream) {
                override fun close() {
                    resources.use { super.close() }
                }
            }
        }

    fun openArchive(connection: RemoteComicConnection, path: List<String>): RemoteArchiveSource =
        openFile(connection, path, longLived = true) { file, resources ->
            val info = file.fileInformation
            val fileSize = info.standardInformation.endOfFile
            if (fileSize < 0L) throw IOException("Invalid SMB archive size")

            object : RemoteArchiveSource {
                override val size = fileSize
                override val cacheVersion: String? = info.basicInformation.let { basic ->
                    val modified = basic.lastWriteTime.windowsTimeStamp
                    val changed = basic.changeTime.windowsTimeStamp
                    if (modified == 0L || changed == 0L) null else
                        "${info.internalInformation.indexNumber}:${basic.creationTime.windowsTimeStamp}:$modified:$changed"
                }
                // SMBJ sends each positional read separately. Closing must wait for active reads.
                private val lifecycleLock = ReentrantReadWriteLock(true)
                private var closed = false

                override fun read(offset: Long, data: ByteArray, length: Int): Int = lifecycleLock.read {
                    require(offset >= 0L && length in 0..data.size)
                    if (closed) throw IOException("SMB archive is closed")
                    if (offset >= size) return@read 0

                    val count = minOf(length.toLong(), size - offset).toInt()
                    var filled = 0
                    try {
                        while (filled < count) {
                            val read = file.read(data, offset + filled, filled, count - filled)
                            if (read <= 0) throw EOFException("SMB archive ended before its reported size")
                            filled += read
                        }
                    } catch (error: SMBRuntimeException) {
                        throw IOException("SMB archive read failed", error)
                    }
                    filled
                }

                override fun close() = lifecycleLock.write {
                    if (closed) return@write
                    closed = true
                    resources.close()
                }
            }
        }

    private inline fun <T> openFile(
        connection: RemoteComicConnection,
        path: List<String>,
        longLived: Boolean = false,
        wrap: (File, SmbResources) -> T,
    ): T {
        val resources = SmbResources()
        try {
            // The receive loop must stay connected while the reader is idle between requests.
            val smbClient = if (longLived) resources.own(createClient(socketTimeoutSeconds = 0)) else client
            val share = resources.share(connection, smbClient)
            val file = resources.own(
                share.openFile(
                    connection.sharePath(path),
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                ),
            )
            return wrap(file, resources)
        } catch (error: Throwable) {
            runCatching { resources.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private fun RemoteComicConnection.sharePath(path: List<String>) =
        (endpoint.pathSegments.dropLastWhile(String::isEmpty).drop(1) + path).joinToString("\\")

    private inner class SmbResources : AutoCloseable {
        private val opened = mutableListOf<AutoCloseable>()

        fun <T : AutoCloseable> own(resource: T): T = resource.also(opened::add)

        fun share(settings: RemoteComicConnection, smbClient: SMBClient = client): DiskShare {
            val connection = own(smbClient.connect(settings.endpoint.host, settings.endpoint.port))
            val authentication = if (settings.username.isEmpty() && settings.password.isEmpty()) {
                AuthenticationContext.guest()
            } else {
                AuthenticationContext(settings.username, settings.password.toCharArray(), settings.domain)
            }
            val session = own(connection.authenticate(authentication))
            return own(session.connectShare(settings.endpoint.pathSegments.first())) as DiskShare
        }

        override fun close() {
            var failure: Throwable? = null
            while (opened.isNotEmpty()) {
                try {
                    opened.removeAt(opened.lastIndex).close()
                } catch (error: Throwable) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
    }
}
