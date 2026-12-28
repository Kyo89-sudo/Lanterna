package com.kyo.lanterna

import android.net.Uri
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.util.EnumSet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class SmbEntry(val name: String, val path: String, val isDir: Boolean, val size: Long) {
    val ext: String get() = name.substringAfterLast('.', "").lowercase()
}

val VIDEO_EXT = setOf(
    "mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "mts", "webm",
    "wmv", "flv", "mpg", "mpeg", "vob", "3gp", "ogv"
)
val SUB_EXT = setOf("srt", "ass", "ssa", "vtt")

/** URI interni: lanternasmb://<idServer>/percorso/nel/share/file.mkv */
object SmbUri {
    const val SCHEME = "lanternasmb"

    fun build(serverId: String, path: String): Uri =
        Uri.Builder().scheme(SCHEME).authority(serverId).path("/" + path.trim('/')).build()

    fun resolve(uri: Uri): Pair<ServerConfig, String> {
        val s = Store.server(uri.authority ?: "") ?: throw IOException("Server non trovato")
        return s to (uri.path ?: "").trim('/')
    }
}

object SmbManager {

    /** Thread che leggono i blocchi in parallelo (più richieste SMB in volo = meno attese). */
    val pool: ExecutorService = Executors.newFixedThreadPool(8, object : java.util.concurrent.ThreadFactory {
        private val n = AtomicInteger()
        override fun newThread(r: Runnable) = Thread(r, "smb-read-${n.incrementAndGet()}").apply { isDaemon = true }
    })

    /** Limita le letture contemporanee al valore scelto nelle impostazioni (2/4/6/8). */
    @Volatile private var limiterSize = 0
    @Volatile private var limiterSem = Semaphore(4)

    @Synchronized
    fun limiter(): Semaphore {
        val n = Store.parallel
        if (n != limiterSize) {
            limiterSem = Semaphore(n)
            limiterSize = n
        }
        return limiterSem
    }

    /**
     * Timeout di una singola richiesta. Deve stare ben sotto ai secondi già in memoria:
     * se la rete si pianta ci si riconnette prima che il video si fermi.
     */
    private const val REQUEST_TIMEOUT_S = 10L

    private val client: SMBClient by lazy {
        SMBClient(
            SmbConfig.builder()
                .withTimeout(REQUEST_TIMEOUT_S, TimeUnit.SECONDS)
                // 0 = nessuna scadenza a riposo. Con un limite, la connessione veniva chiusa ogni
                // volta che il buffer era pieno (o il video in pausa) per più di un minuto.
                // Le connessioni morte le scopre comunque il timeout delle richieste.
                .withSoTimeout(0, TimeUnit.SECONDS)
                .withReadBufferSize(4 * 1024 * 1024)
                .withSecurityProvider(BCSecurityProvider())
                .build()
        )
    }

    /** Connessione TCP + cartella condivisa: vivono e muoiono insieme. */
    class Link internal constructor(internal val conn: Connection, internal val share: DiskShare) {
        // DiskShare.isConnected da solo non basta: resta "true" anche se la rete è caduta.
        internal val alive: Boolean
            get() = runCatching { conn.isConnected && share.isConnected }.getOrDefault(false)
    }

    private val links = HashMap<String, Link>()

    @Synchronized
    private fun link(s: ServerConfig): Link {
        links[s.id]?.let {
            if (it.alive) return it
            links.remove(s.id)
            abort(it.conn)
        }
        val conn = if (s.port > 0) client.connect(s.host, s.port) else client.connect(s.host)
        try {
            val auth = if (s.user.isBlank()) AuthenticationContext.guest()
            else AuthenticationContext(s.user, s.password.toCharArray(), s.domain.ifBlank { null })
            val sh = conn.authenticate(auth).connectShare(s.share) as? DiskShare
                ?: throw IOException("'${s.share}' non è una cartella condivisa")
            return Link(conn, sh).also { links[s.id] = it }
        } catch (e: Exception) {
            abort(conn)
            throw e
        }
    }

    /**
     * Chiude subito il socket, senza salutare il server (che potrebbe non rispondere più).
     * Chiudere solo la cartella non basta: smbj riuserebbe la stessa connessione morta.
     */
    private fun abort(conn: Connection) {
        runCatching { conn.close(true) }
        // sveglia subito le altre letture in attesa su questa connessione
        runCatching { conn.handleError(IOException("connessione SMB interrotta")) }
    }

    /** Scarta la connessione, ma solo se è ancora quella che ha dato errore. */
    @Synchronized
    private fun drop(id: String, bad: Link) {
        if (links[id] !== bad) return
        links.remove(id)
        abort(bad.conn)
    }

    @Synchronized
    fun invalidate(id: String) {
        links.remove(id)?.let { abort(it.conn) }
    }

    /** Esegue l'operazione; se la connessione è caduta riconnette e riprova una volta. */
    private fun <T> withLink(s: ServerConfig, block: (Link) -> T): T {
        var used: Link? = null
        try {
            return block(link(s).also { used = it })
        } catch (e: Exception) {
            // Il server ha risposto con un errore (es. file inesistente): la connessione è sana,
            // e buttarla interromperebbe il video in riproduzione. Se però la sessione è scaduta si riparte.
            if (e is SMBApiException && e.status !in SESSION_LOST) throw IOException(e.message, e)
            // Salto o uscita durante l'apertura: il thread è stato interrotto, la rete non c'entra.
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("interrotto")
            used?.let { drop(s.id, it) }
            try {
                return block(link(s))
            } catch (e2: Exception) {
                throw if (e2 is IOException) e2 else IOException(e2.message ?: e2.javaClass.simpleName, e2)
            }
        }
    }

    private val SESSION_LOST = setOf(
        NtStatus.STATUS_NETWORK_NAME_DELETED,
        NtStatus.STATUS_USER_SESSION_DELETED,
        NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
        NtStatus.STATUS_CONNECTION_DISCONNECTED,
        NtStatus.STATUS_CONNECTION_RESET
    )

    private fun smbPath(path: String) = path.trim('/').replace('/', '\\')

    fun list(s: ServerConfig, path: String): List<SmbEntry> = withLink(s) { l ->
        l.share.list(smbPath(path))
            .filter { it.fileName != "." && it.fileName != ".." }
            .filter { (it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_HIDDEN.value) == 0L }
            .map {
                val isDir = (it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                SmbEntry(it.fileName, (path.trim('/') + "/" + it.fileName).trim('/'), isDir, it.endOfFile)
            }
            .sortedWith(compareBy<SmbEntry>({ !it.isDir }, { it.name.lowercase() }))
    }

    /** Apre il file: l'handle restituito si riconnette da solo se la rete cade durante la lettura. */
    fun openFile(s: ServerConfig, path: String): SmbFile {
        val (l, f) = openRaw(s, path)
        return SmbFile(s, path, l, f)
    }

    internal fun openRaw(s: ServerConfig, path: String): Pair<Link, File> = withLink(s) { l ->
        l to l.share.openFile(
            smbPath(path),
            EnumSet.of(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null
        )
    }

    internal fun reportFailure(s: ServerConfig, l: Link) = drop(s.id, l)

    fun fileSize(f: SmbFile): Long = f.size
}

/**
 * File remoto che sopravvive alle cadute di rete. Se una lettura fallisce o non riceve risposta,
 * riapre connessione e file e rilegge lo stesso punto: il read-ahead già in RAM non va perso
 * e il player non si accorge di nulla finché ha buffer.
 */
class SmbFile internal constructor(
    private val server: ServerConfig,
    private val path: String,
    link: SmbManager.Link,
    file: File
) : Closeable {
    private class Handle(val link: SmbManager.Link, val file: File)

    private val lock = Any()
    @Volatile private var handle = Handle(link, file)
    @Volatile private var closed = false

    val size: Long by lazy { handle.file.getFileInformation(FileStandardInformation::class.java).endOfFile }

    fun read(buf: ByteArray, fileOffset: Long, bufOffset: Int, length: Int): Int {
        var deadline = 0L
        var attempt = 0
        while (true) {
            if (closed) throw InterruptedIOException("chiuso")
            val h = handle
            try {
                return h.file.read(buf, fileOffset, bufOffset, length)
            } catch (e: Exception) {
                if (closed) throw InterruptedIOException("chiuso")
                val now = System.nanoTime()
                if (attempt == 0) deadline = now + GIVE_UP_NS
                else if (now - deadline > 0) throw IOException(e.message ?: "errore lettura SMB", e)
                attempt++
                SmbManager.reportFailure(server, h.link)
                runCatching { reopen(h) }
                // il primo tentativo è immediato, poi attese crescenti fino a 3 secondi
                if (handle === h) Thread.sleep(minOf(500L * attempt, 3000L))
            }
        }
    }

    /** Un solo thread riapre; gli altri che hanno fallito sullo stesso handle trovano quello nuovo. */
    private fun reopen(old: Handle) = synchronized(lock) {
        if (closed || handle !== old) return@synchronized
        val (l, f) = SmbManager.openRaw(server, path)
        handle = Handle(l, f)
        SmbStats.reconnects.incrementAndGet()
        if (closed) runCatching { f.closeNoWait() }
    }

    /** Non aspetta la risposta del server: con la rete ferma bloccherebbe salti e uscita. */
    override fun close() {
        closed = true
        runCatching { handle.file.closeNoWait() }
    }

    private companion object {
        const val GIVE_UP_NS = 45_000_000_000L
    }
}
