package com.pocketdav.app.smb

import android.os.StatFs
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import kotlin.concurrent.thread

private object St {
    const val SUCCESS = 0
    const val PENDING = 0x103
    const val NOTIFY_CLEANUP = 0x10B
    const val BUFFER_OVERFLOW = 0x80000005.toInt()
    const val NO_MORE_FILES = 0x80000006.toInt()
    const val INVALID_INFO_CLASS = 0xC0000003.toInt()
    const val INFO_LENGTH_MISMATCH = 0xC0000004.toInt()
    const val INVALID_PARAMETER = 0xC000000D.toInt()
    const val NO_SUCH_FILE = 0xC000000F.toInt()
    const val INVALID_DEVICE_REQUEST = 0xC0000010.toInt()
    const val END_OF_FILE = 0xC0000011.toInt()
    const val MORE_PROCESSING = 0xC0000016.toInt()
    const val ACCESS_DENIED = 0xC0000022.toInt()
    const val OBJECT_NAME_INVALID = 0xC0000033.toInt()
    const val OBJECT_NAME_NOT_FOUND = 0xC0000034.toInt()
    const val OBJECT_NAME_COLLISION = 0xC0000035.toInt()
    const val OBJECT_PATH_NOT_FOUND = 0xC000003A.toInt()
    const val LOGON_FAILURE = 0xC000006D.toInt()
    const val DISK_FULL = 0xC000007F.toInt()
    const val FILE_IS_A_DIRECTORY = 0xC00000BA.toInt()
    const val NOT_SUPPORTED = 0xC00000BB.toInt()
    const val NETWORK_NAME_DELETED = 0xC00000C9.toInt()
    const val BAD_NETWORK_NAME = 0xC00000CC.toInt()
    const val DIRECTORY_NOT_EMPTY = 0xC0000101.toInt()
    const val NOT_A_DIRECTORY = 0xC0000103.toInt()
    const val CANCELLED = 0xC0000120.toInt()
    const val FILE_CLOSED = 0xC0000128.toInt()
    const val USER_SESSION_DELETED = 0xC0000203.toInt()
    const val NOT_FOUND = 0xC0000225.toInt()
    const val NOT_A_REPARSE_POINT = 0xC0000275.toInt()
}

private object Cmd {
    const val NEGOTIATE = 0
    const val SESSION_SETUP = 1
    const val LOGOFF = 2
    const val TREE_CONNECT = 3
    const val TREE_DISCONNECT = 4
    const val CREATE = 5
    const val CLOSE = 6
    const val FLUSH = 7
    const val READ = 8
    const val WRITE = 9
    const val LOCK = 10
    const val IOCTL = 11
    const val CANCEL = 12
    const val ECHO = 13
    const val QUERY_DIRECTORY = 14
    const val CHANGE_NOTIFY = 15
    const val QUERY_INFO = 16
    const val SET_INFO = 17
    const val OPLOCK_BREAK = 18
}

private const val SMB2_MAGIC = 0x424D53FE // FE 'S' 'M' 'B'
private const val FLAG_RESPONSE = 0x1
private const val FLAG_ASYNC = 0x2
private const val FLAG_RELATED = 0x4
private const val FLAG_SIGNED = 0x8
private const val MAX_IO = 4 * 1024 * 1024
private const val MAX_FRAME = 16 * 1024 * 1024
private const val EPOCH_DIFF_MS = 11644473600000L

private class Reply(val status: Int, val body: ByteArray, val forceSign: Boolean = false, val asyncId: Long = 0)

private class Built(val bytes: ByteArray, val key: ByteArray?)

private class Session(val id: Long) {
    var ntlm: NtlmServer? = null
    var key: ByteArray? = null
    var authenticated = false
    var signingRequired = false
    val trees = HashMap<Int, Boolean>() // treeId -> is IPC$
}

private class Open(val id: Long, var file: File, var name: String, val isDir: Boolean) {
    var raf: RandomAccessFile? = null
    var writable = false
    var deleteOnClose = false
    var created = false
    var listing: List<Pair<String, File>>? = null
    var listPos = 0
    var bytesRead = 0L
    var bytesWritten = 0L
    var leaseKey: String? = null
    var parentLeaseKey: String? = null

    fun channel(write: Boolean): FileChannel {
        val current = raf
        if (current != null && (!write || writable)) return current.channel
        current?.close()
        val r = RandomAccessFile(file, if (write) "rw" else "r")
        raf = r
        writable = write
        return r.channel
    }

    fun closeFile() {
        runCatching { raf?.close() }
        raf = null
    }
}

/** File details from a single stat() call. */
private class Meta(val isDir: Boolean, val size: Long, val mtimeMs: Long)

/** A caching permission handed to the client: it may keep the file or folder open and cached. */
private class Lease(val key: String, val rawKey: ByteArray, val file: File, val isDir: Boolean, val state: Int, var epoch: Int) {
    @Volatile var resync = false   // the lease holder changed the file itself: don't treat as foreign change
    var signature = 0L
    var lastPoll = 0L
}

private class LeaseRequest(val key: String, val rawKey: ByteArray, val state: Int, val v2: Boolean, val flags: Int, val parentKey: ByteArray?, val epoch: Int)

private class PendingNotify(val asyncId: Long, val mid: Long, val sessionId: Long, val fileId: Long, val signed: Boolean)

/** One parsed request header. */
private class Msg(val f: ByteArray, val o: Int, val end: Int) {
    val b = o + 64
    val creditCharge = f.u16(o + 6)
    val cmd = f.u16(o + 12)
    val creditRequest = f.u16(o + 14)
    val flags = f.u32(o + 16)
    val mid = f.u64(o + 24)
    var treeId = f.u32(o + 36)
    var sessionId = f.u64(o + 40)
    val related get() = flags and FLAG_RELATED != 0
    val signed get() = flags and FLAG_SIGNED != 0
}

private class Compound {
    var sessionId = 0L
    var treeId = 0
    var fileId = -1L
    var createStatus = St.SUCCESS
}

internal class SmbConnection(
    private val socket: Socket,
    private val cfg: SmbConfig,
    private val server: SmbServer,
    private val listener: SmbListener,
) {
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1 shl 16))
    private val output = BufferedOutputStream(socket.getOutputStream(), 1 shl 16)
    private val client: String = socket.inetAddress?.hostAddress ?: "?"
    private val root: File = cfg.root

    private var dialect = 0
    private val sessions = HashMap<Long, Session>()
    private val opens = HashMap<Long, Open>()
    private val pending = HashMap<Long, PendingNotify>()
    private val asyncOut = ArrayList<ByteArray>()
    private var nextSessionId = (SecureRandom().nextLong() and 0x0000FFFFFFFFFFFFL) or 0x1000L
    private var nextTreeId = 1
    private var nextFileId = 1L
    private var nextAsyncId = 1L

    /** Per-request tracing: `adb shell setprop log.tag.PocketSMB DEBUG`, then reconnect. */
    private val debug = android.util.Log.isLoggable(TAG, android.util.Log.DEBUG)
    private var dbg: String? = null

    private var cmac: SmbCrypto.Cmac? = null
    private var cmacKey: ByteArray? = null

    private val leases = HashMap<String, Lease>()
    private var poller: Thread? = null
    private val sendLock = Any()

    fun run() {
        try {
            while (true) {
                val frame = readFrame() ?: break
                handleFrame(frame)
            }
        } catch (_: IOException) {
        } finally {
            opens.values.forEach { finishOpen(it) }
            opens.clear()
        }
    }

    // ------------------------------------------------------------ transport

    private fun readFrame(): ByteArray? {
        while (true) {
            val type = try {
                input.readUnsignedByte()
            } catch (_: EOFException) {
                return null
            }
            val len = (input.readUnsignedByte() shl 16) or (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
            if (len > MAX_FRAME) throw IOException("frame too large")
            val frame = ByteArray(len)
            input.readFully(frame)
            if (type == 0) return frame // anything else is a NetBIOS keep-alive
        }
    }

    private fun sendFrame(buf: ByteArray, len: Int) = synchronized(sendLock) {
        output.write(0)
        output.write(len shr 16)
        output.write(len shr 8)
        output.write(len)
        output.write(buf, 0, len)
        output.flush()
    }

    private fun handleFrame(f: ByteArray) {
        if (f.size >= 4 && f.u32(0) == 0x424D53FF.toInt()) {
            // Old-style SMB1 negotiate: answer "talk SMB2 to me".
            val w = Out(256)
            writeHeader(w, Cmd.NEGOTIATE, St.SUCCESS, 1, FLAG_RESPONSE, 0, 0, 0, 0, 0)
            w.bytes(negotiateBody(0x02FF))
            sendFrame(w.buf, w.size)
            return
        }
        val built = ArrayList<Built>(4)
        val cs = Compound()
        var o = 0
        while (f.size - o >= 64 && f.u32(o) == SMB2_MAGIC) {
            val next = f.u32(o + 20)
            val end = if (next > 0) minOf(o + next, f.size) else f.size
            handleMessage(f, o, end, cs)?.let { built += it }
            if (next <= 0) break
            o += next
        }
        if (built.isNotEmpty()) {
            val total = Out(built.sumOf { it.bytes.size + 8 })
            for ((i, b) in built.withIndex()) {
                val start = total.size
                total.bytes(b.bytes)
                if (i < built.lastIndex) {
                    total.alignTo(8)
                    total.putU32(start + 20, total.size - start)
                }
                if (b.key != null) sign(total.buf, start, total.size - start, b.key)
            }
            sendFrame(total.buf, total.size)
        }
        if (asyncOut.isNotEmpty()) {
            asyncOut.forEach { sendFrame(it, it.size) }
            asyncOut.clear()
        }
    }

    private fun writeHeader(
        w: Out, cmd: Int, status: Int, credits: Int, flags: Int, mid: Long,
        treeId: Int, sessionId: Long, creditCharge: Int, asyncId: Long,
    ) {
        w.u32(SMB2_MAGIC).u16(64).u16(creditCharge).u32(status).u16(cmd).u16(credits).u32(flags).u32(0).u64(mid)
        if (asyncId != 0L) w.u64(asyncId) else w.u32(0).u32(treeId)
        w.u64(sessionId).zeros(16)
    }

    private fun sign(buf: ByteArray, off: Int, len: Int, key: ByteArray) {
        buf[off + 16] = (buf[off + 16].toInt() or FLAG_SIGNED).toByte()
        java.util.Arrays.fill(buf, off + 48, off + 64, 0)
        System.arraycopy(mac(key, buf, off, len), 0, buf, off + 48, 16)
    }

    /** SMB 3.x signs with AES-CMAC, SMB 2.x with HMAC-SHA256. */
    private fun mac(key: ByteArray, buf: ByteArray, off: Int, len: Int): ByteArray {
        if (dialect < 0x0300) return SmbCrypto.hmacSha256(key, buf, off, len)
        var c = cmac
        if (c == null || cmacKey !== key) {
            c = SmbCrypto.Cmac(key)
            cmac = c
            cmacKey = key
        }
        return c.mac(buf, off, len)
    }

    private fun verify(f: ByteArray, o: Int, end: Int, key: ByteArray): Boolean {
        val sent = f.copyOfRange(o + 48, o + 64)
        java.util.Arrays.fill(f, o + 48, o + 64, 0)
        val mac = mac(key, f, o, end - o)
        System.arraycopy(sent, 0, f, o + 48, 16)
        return MessageDigest.isEqual(mac.copyOf(16), sent)
    }

    // ------------------------------------------------------------ dispatch

    private fun handleMessage(f: ByteArray, o: Int, end: Int, cs: Compound): Built? {
        val m = Msg(f, o, end)
        if (m.related) {
            if (m.sessionId == -1L) m.sessionId = cs.sessionId
            if (m.treeId == -1) m.treeId = cs.treeId
        }
        if (m.cmd == Cmd.CANCEL) {
            cancel(m)
            return null
        }
        val t0 = System.nanoTime()
        dbg = null
        val reply = try {
            dispatch(m, cs)
        } catch (e: FileNotFoundException) {
            err(St.OBJECT_NAME_NOT_FOUND)
        } catch (e: IOException) {
            err(if (e.message?.contains("ENOSPC") == true) St.DISK_FULL else St.ACCESS_DENIED)
        } catch (e: SecurityException) {
            err(St.ACCESS_DENIED)
        } catch (e: IndexOutOfBoundsException) {
            err(St.INVALID_PARAMETER)
        } catch (e: IllegalArgumentException) {
            err(St.INVALID_PARAMETER)
        }
        cs.sessionId = m.sessionId
        cs.treeId = m.treeId
        if (debug) {
            android.util.Log.d(
                TAG,
                "cmd=${m.cmd} st=${Integer.toHexString(reply.status)} ${(System.nanoTime() - t0) / 1000}us out=${reply.body.size} cr=${m.creditRequest}/${m.creditCharge} fl=${m.flags} ${dbg ?: ""}",
            )
        }

        var flags = FLAG_RESPONSE
        if (m.related) flags = flags or FLAG_RELATED
        if (reply.asyncId != 0L) flags = flags or FLAG_ASYNC
        val credits = m.creditRequest.coerceIn(1, 1024)
        val w = Out(64 + reply.body.size)
        writeHeader(w, m.cmd, reply.status, credits, flags, m.mid, m.treeId, m.sessionId, m.creditCharge, reply.asyncId)
        w.bytes(reply.body)
        val key = sessions[m.sessionId]?.key
        val doSign = key != null && reply.status != St.PENDING && (m.signed || reply.forceSign)
        return Built(if (w.size == w.buf.size) w.buf else w.toByteArray(), if (doSign) key else null)
    }

    private fun dispatch(m: Msg, cs: Compound): Reply {
        val session = sessions[m.sessionId]
        val key = session?.key
        if (m.signed && key != null && !verify(m.f, m.o, m.end, key)) return err(St.ACCESS_DENIED)
        when (m.cmd) {
            Cmd.NEGOTIATE -> return negotiate(m)
            Cmd.SESSION_SETUP -> return sessionSetup(m)
            Cmd.ECHO -> return Reply(St.SUCCESS, BODY4)
        }
        if (session == null || !session.authenticated) return err(St.USER_SESSION_DELETED)
        if (session.signingRequired && !m.signed) return err(St.ACCESS_DENIED)
        when (m.cmd) {
            Cmd.LOGOFF -> {
                sessions.remove(session.id)
                return Reply(St.SUCCESS, BODY4)
            }
            Cmd.TREE_CONNECT -> return treeConnect(m, session)
            Cmd.OPLOCK_BREAK -> {
                // Lease break acknowledgement (36 bytes). Echo it back; the lease is already gone here.
                if (m.f.u16(m.b) != 36) return err(St.INVALID_PARAMETER)
                return Reply(
                    St.SUCCESS,
                    Out(36).u16(36).u16(0).u32(0).bytes(m.f, m.b + 8, 16).u32(m.f.u32(m.b + 24)).u64(0).toByteArray(),
                )
            }
        }
        val isIpc = session.trees[m.treeId] ?: return err(St.NETWORK_NAME_DELETED)
        return when (m.cmd) {
            Cmd.TREE_DISCONNECT -> {
                session.trees.remove(m.treeId)
                Reply(St.SUCCESS, BODY4)
            }
            Cmd.CREATE -> {
                val r = if (isIpc) err(St.OBJECT_NAME_NOT_FOUND) else create(m, cs)
                cs.createStatus = r.status
                if (r.status != St.SUCCESS) cs.fileId = -1L
                r
            }
            Cmd.CLOSE -> close(m, cs)
            Cmd.FLUSH -> withOpen(m, cs, m.b + 8) { open ->
                open.raf?.takeIf { open.writable }?.channel?.force(false)
                Reply(St.SUCCESS, BODY4)
            }
            Cmd.READ -> read(m, cs)
            Cmd.WRITE -> write(m, cs)
            Cmd.LOCK -> withOpen(m, cs, m.b + 8) { Reply(St.SUCCESS, BODY4) }
            Cmd.IOCTL -> ioctl(m, cs)
            Cmd.QUERY_DIRECTORY -> queryDirectory(m, cs)
            Cmd.CHANGE_NOTIFY -> changeNotify(m, cs)
            Cmd.QUERY_INFO -> queryInfo(m, cs)
            Cmd.SET_INFO -> setInfo(m, cs)
            else -> err(St.NOT_SUPPORTED)
        }
    }

    private fun err(status: Int) = Reply(status, ERROR_BODY)

    private inline fun withOpen(m: Msg, cs: Compound, at: Int, block: (Open) -> Reply): Reply {
        var id = m.f.u64(at + 8)
        if (id == -1L && m.related) {
            if (cs.fileId == -1L) return err(if (cs.createStatus != St.SUCCESS) cs.createStatus else St.FILE_CLOSED)
            id = cs.fileId
        }
        val open = opens[id] ?: return err(St.FILE_CLOSED)
        cs.fileId = id
        return block(open)
    }

    // ------------------------------------------------------------ negotiate / session / tree

    private fun negotiate(m: Msg): Reply {
        val count = m.f.u16(m.b + 2)
        var best = 0
        for (i in 0 until count) {
            val d = m.f.u16(m.b + 36 + i * 2)
            if ((d == 0x0302 || d == 0x0300 || d == 0x0210 || d == 0x0202) && d > best) best = d
        }
        // Clients that only offer SMB 3.x still list 2.1 unless an admin disabled it.
        if (best == 0) return err(St.NOT_SUPPORTED)
        dialect = best
        return Reply(St.SUCCESS, negotiateBody(best))
    }

    // LEASING 0x2, LARGE_MTU 0x4, DIRECTORY_LEASING 0x20
    private fun capabilities(d: Int) = when {
        d >= 0x0300 -> 0x2 or 0x4 or 0x20
        d >= 0x0210 -> 0x2 or 0x4
        else -> 0
    }
    private fun maxIo(d: Int) = if (d >= 0x0210) MAX_IO else 65536

    private fun negotiateBody(d: Int): ByteArray {
        val sec = Spnego.negTokenInit
        val io = maxIo(d)
        return Out(128)
            .u16(65).u16(1).u16(d).u16(0)
            .u64(server.guid.leastSignificantBits).u64(server.guid.mostSignificantBits)
            .u32(capabilities(d)).u32(io).u32(io).u32(io)
            .u64(fileTime(System.currentTimeMillis())).u64(fileTime(server.startTime))
            .u16(128).u16(sec.size).u32(0).bytes(sec)
            .toByteArray()
    }

    private fun sessionSetup(m: Msg): Reply {
        val f = m.f
        val secMode = f.u8(m.b + 3)
        val off = m.o + f.u16(m.b + 12)
        val len = f.u16(m.b + 14)
        val p = Spnego.findNtlm(f, off, len)
        if (p < 0) return err(St.LOGON_FAILURE)
        val wrapped = p != off
        when (f.u32(p + 8)) {
            1 -> {
                val s = Session(nextSessionId++)
                val ntlm = NtlmServer(cfg.username, cfg.password)
                s.ntlm = ntlm
                sessions[s.id] = s
                m.sessionId = s.id
                val challenge = ntlm.challengeMessage(f.u32(p + 12))
                return Reply(St.MORE_PROCESSING, sessionSetupBody(if (wrapped) Spnego.challenge(challenge) else challenge))
            }
            3 -> {
                val s = sessions[m.sessionId] ?: return err(St.USER_SESSION_DELETED)
                val key = s.ntlm?.authenticate(f, p, off + len)
                s.ntlm = null
                if (key == null) {
                    sessions.remove(s.id)
                    return err(St.LOGON_FAILURE)
                }
                s.key = if (dialect >= 0x0300) SmbCrypto.smb3SigningKey(key) else key
                s.authenticated = true
                s.signingRequired = secMode and 2 != 0
                return Reply(
                    St.SUCCESS,
                    sessionSetupBody(if (wrapped) Spnego.accepted else ByteArray(0)),
                    forceSign = s.signingRequired || dialect >= 0x0300,
                )
            }
            else -> return err(St.LOGON_FAILURE)
        }
    }

    private fun sessionSetupBody(token: ByteArray): ByteArray {
        val w = Out(8 + token.size + 1).u16(9).u16(0).u16(72).u16(token.size).bytes(token)
        if (token.isEmpty()) w.u8(0)
        return w.toByteArray()
    }

    private fun treeConnect(m: Msg, session: Session): Reply {
        val f = m.f
        val path = f.utf16(m.o + f.u16(m.b + 4), f.u16(m.b + 6))
        val share = path.substringAfterLast('\\')
        val isIpc = share.equals("IPC$", ignoreCase = true)
        if (!isIpc && !share.equals(cfg.shareName, ignoreCase = true)) return err(St.BAD_NETWORK_NAME)
        val id = nextTreeId++
        session.trees[id] = isIpc
        m.treeId = id
        val access = if (cfg.readOnly && !isIpc) 0x001200A9 else 0x001F01FF
        return Reply(St.SUCCESS, Out(16).u16(16).u8(if (isIpc) 2 else 1).u8(0).u32(0).u32(0).u32(access).toByteArray())
    }

    // ------------------------------------------------------------ files

    private fun resolve(name: String): File? {
        val segs = name.split('\\').filter { it.isNotEmpty() }
        if (segs.any { it == ".." || it == "." || it.contains('/') || it.contains('\u0000') }) return null
        return if (segs.isEmpty()) root else File(root, segs.joinToString("/"))
    }

    private fun eventPath(name: String) = "/" + name.replace('\\', '/')

    private fun create(m: Msg, cs: Compound): Reply {
        val f = m.f
        val disposition = f.u32(m.b + 36)
        val options = f.u32(m.b + 40)
        val nameLen = f.u16(m.b + 46)
        val name = (if (nameLen > 0) f.utf16(m.o + f.u16(m.b + 44), nameLen) else "").trim('\\')
        if (debug) dbg = "create '$name' disp=$disposition opt=${Integer.toHexString(options)} acc=${Integer.toHexString(f.u32(m.b + 24))} oplock=${f.u8(m.b + 3)} ctx=${contextNames(m)}"
        if (name.contains(':')) return err(St.OBJECT_NAME_INVALID) // alternate data streams
        val file = resolve(name) ?: return err(St.OBJECT_NAME_INVALID)
        val wantDir = options and 0x1 != 0
        val wantFile = options and 0x40 != 0
        val deleteOnClose = options and 0x1000 != 0
        if (deleteOnClose && (cfg.readOnly || file == root)) return err(St.ACCESS_DENIED)

        val action: Int
        var created = false
        if (file.exists()) {
            val isDir = file.isDirectory
            if (isDir && wantFile) return err(St.FILE_IS_A_DIRECTORY)
            if (!isDir && wantDir) return err(St.NOT_A_DIRECTORY)
            when (disposition) {
                2 -> return err(St.OBJECT_NAME_COLLISION)
                1, 3 -> action = 1
                0, 4, 5 -> {
                    if (isDir || cfg.readOnly) return err(St.ACCESS_DENIED)
                    RandomAccessFile(file, "rw").use { it.setLength(0) }
                    action = if (disposition == 0) 0 else 3
                }
                else -> return err(St.INVALID_PARAMETER)
            }
        } else {
            val parentOk = file.parentFile?.isDirectory == true
            if (disposition == 1 || disposition == 4) {
                return err(if (parentOk) St.OBJECT_NAME_NOT_FOUND else St.OBJECT_PATH_NOT_FOUND)
            }
            if (!parentOk) return err(St.OBJECT_PATH_NOT_FOUND)
            if (cfg.readOnly) return err(St.ACCESS_DENIED)
            val ok = if (wantDir) file.mkdir() else file.createNewFile()
            if (!ok) return err(St.ACCESS_DENIED)
            if (wantDir) listener.onEvent(SmbEvent(SmbEvent.Kind.MKDIR, eventPath(name), client))
            created = true
            action = 2
        }

        val meta = meta(file)
        val open = Open(nextFileId++, file, name, meta?.isDir == true)
        open.deleteOnClose = deleteOnClose
        open.created = created && !open.isDir
        opens[open.id] = open
        cs.fileId = open.id

        // Answer the create contexts Windows attaches; without them it asks again with extra requests.
        val contexts = ArrayList<ByteArray>(3)
        var leased = false
        if (f.u8(m.b + 3) == 0xFF && capabilities(dialect) and 0x2 != 0) {
            parseLeaseRequest(m)?.let { req ->
                open.parentLeaseKey = req.parentKey?.let(::hex)
                if (action != 1) touchParent(open) // we just added or replaced an entry in the parent folder
                contexts += grantLease(req, open)
                leased = true
            }
        }
        val asked = contextNames(m)
        if (asked.contains("MxAc")) {
            contexts += createContext(0x6341784D, Out(8).u32(0).u32(if (cfg.readOnly) 0x001200A9 else 0x001F01FF).toByteArray())
        }
        if (asked.contains("QFid")) {
            contexts += createContext(0x64694651, Out(32).u64(fileIndex(file)).u64(VOLUME_SERIAL.toLong()).zeros(16).toByteArray())
        }
        val chain = Out(64)
        for ((i, c) in contexts.withIndex()) {
            val start = chain.size
            chain.bytes(c)
            if (i < contexts.lastIndex) {
                chain.alignTo(8)
                chain.putU32(start, chain.size - start)
            }
        }
        val context = if (chain.size == 0) NO_BYTES else chain.toByteArray()

        val w = Out(89 + context.size).u16(89).u8(if (leased) 0xFF else 0).u8(0).u32(action)
        writeTimesSizeAttrs(w, file, meta)
        w.u32(0).u64(open.id).u64(open.id)
        if (context.isEmpty()) w.u32(0).u32(0).u8(0) else w.u32(152).u32(context.size).bytes(context)
        return Reply(St.SUCCESS, w.toByteArray())
    }

    /** Creation/Access/Write/Change times, AllocationSize, EndOfFile, Attributes (52 bytes). */
    private fun writeTimesSizeAttrs(w: Out, file: File, known: Meta? = null) {
        val mt = known ?: meta(file) ?: Meta(false, 0, 0)
        val t = fileTime(mt.mtimeMs)
        val size = if (mt.isDir) 0L else mt.size
        w.u64(t).u64(t).u64(t).u64(t).u64(alloc(size)).u64(size).u32(attrs(file, mt.isDir))
    }

    // ------------------------------------------------------------ leases

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun contextNames(m: Msg): String {
        val f = m.f
        var c = m.o + f.u32(m.b + 48)
        val end = c + f.u32(m.b + 52)
        if (c <= m.o || end > m.end) return "-"
        val names = StringBuilder()
        while (c + 16 <= end) {
            val nameAt = c + f.u16(c + 4)
            val len = f.u16(c + 6)
            if (len == 4 && nameAt + 4 <= end) names.append(String(f, nameAt, 4, Charsets.ISO_8859_1)).append(',')
            else names.append("len").append(len).append(',')
            val next = f.u32(c)
            if (next <= 0) break
            c += next
        }
        return names.toString()
    }

    /** Finds the "RqLs" create context, if the client asked for a lease. */
    private fun parseLeaseRequest(m: Msg): LeaseRequest? {
        val f = m.f
        var c = m.o + f.u32(m.b + 48)
        val end = c + f.u32(m.b + 52)
        if (c <= m.o || end > m.end) return null
        while (c + 16 <= end) {
            val next = f.u32(c)
            val nameAt = c + f.u16(c + 4)
            val dataAt = c + f.u16(c + 10)
            val dataLen = f.u32(c + 12)
            if (f.u16(c + 6) == 4 && nameAt + 4 <= end && f.u32(nameAt) == 0x734C7152 /* "RqLs" */ &&
                dataLen >= 32 && dataAt + dataLen <= end
            ) {
                val raw = f.copyOfRange(dataAt, dataAt + 16)
                val v2 = dataLen >= 52
                val flags = f.u32(dataAt + 20)
                return LeaseRequest(
                    key = hex(raw), rawKey = raw, state = f.u32(dataAt + 16), v2 = v2, flags = flags,
                    parentKey = if (v2 && flags and 0x4 != 0) f.copyOfRange(dataAt + 32, dataAt + 48) else null,
                    epoch = if (v2) f.u16(dataAt + 48) else 0,
                )
            }
            if (next <= 0) break
            c += next
        }
        return null
    }

    /**
     * Grants read + handle caching (never write caching). Returns the response create context.
     * Folder leases need the v2 request that SMB 3 clients send.
     */
    private fun grantLease(req: LeaseRequest, open: Open): ByteArray {
        var state = 0
        var epoch = req.epoch
        val allowed = !open.deleteOnClose && (!open.isDir || (req.v2 && dialect >= 0x0300))
        if (allowed) synchronized(leases) {
            val existing = leases[req.key]
            if (existing != null) {
                if (existing.file == open.file) {
                    state = existing.state
                    epoch = existing.epoch
                    open.leaseKey = req.key
                }
            } else if (req.state and 0x1 != 0 && leases.size < MAX_LEASES) {
                val lease = Lease(req.key, req.rawKey, open.file, open.isDir, req.state and 0x3, req.epoch + 1)
                lease.signature = signature(open.file)
                leases[req.key] = lease
                state = lease.state
                epoch = lease.epoch
                open.leaseKey = req.key
                startPoller()
            }
        }
        val w = Out(52).bytes(req.rawKey).u32(state).u32(if (req.parentKey != null) 0x4 else 0).u64(0)
        if (req.v2) w.bytes(req.parentKey ?: ByteArray(16)).u16(epoch).u16(0)
        return createContext(0x734C7152, w.toByteArray())
    }

    /** One create context with a 4-character name (given as a little-endian int). */
    private fun createContext(name: Int, data: ByteArray): ByteArray =
        Out(24 + data.size).u32(0).u16(16).u16(4).u16(0).u16(24).u32(data.size).u32(name).u32(0).bytes(data).toByteArray()

    /** The lease holder is changing this file itself: keep its lease. */
    private fun touch(open: Open) {
        val key = open.leaseKey ?: return
        synchronized(leases) { leases[key]?.resync = true }
    }

    /** The client named the parent folder's lease, so it already knows this folder is changing. */
    private fun touchParent(open: Open) {
        val key = open.parentLeaseKey ?: return
        synchronized(leases) { leases[key]?.takeIf { it.isDir && it.file == open.file.parentFile }?.resync = true }
    }

    private fun signature(file: File): Long = try {
        val st = android.system.Os.stat(file.path)
        val nanos = if (android.os.Build.VERSION.SDK_INT >= 27) st.st_mtim.tv_nsec else 0L
        (st.st_mtime * 1_000_000_007L) xor (st.st_size * 31L) xor nanos
    } catch (_: Exception) {
        -1L
    }

    private fun startPoller() {
        if (poller != null) return
        poller = thread(name = "smb-leases", isDaemon = true) {
            try {
                while (!socket.isClosed) {
                    Thread.sleep(LEASE_POLL_MS)
                    pollLeases()
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Android can't tell us when another app (camera, gallery, WebDAV…) changes a file, so leased
     * files and folders are re-checked regularly and the lease is taken back when something changed.
     */
    private fun pollLeases() {
        val now = System.currentTimeMillis()
        val snapshot = synchronized(leases) { leases.values.toList() }
        var fileBudget = 40
        for (lease in snapshot) {
            if (!lease.isDir) {
                if (now - lease.lastPoll < FILE_LEASE_POLL_MS || fileBudget-- <= 0) continue
            }
            lease.lastPoll = now
            val resync = lease.resync
            if (resync) lease.resync = false
            val sig = signature(lease.file)
            if (resync) lease.signature = sig else if (sig != lease.signature) breakLease(lease)
        }
    }

    private fun breakLease(lease: Lease) {
        synchronized(leases) {
            if (leases[lease.key] !== lease) return
            leases.remove(lease.key)
        }
        val w = Out(108)
        writeHeader(w, Cmd.OPLOCK_BREAK, St.SUCCESS, 0, FLAG_RESPONSE, -1L, 0, 0, 0, 0)
        w.u16(44).u16(lease.epoch + 1).u32(if (lease.state and 0x2 != 0) 1 else 0)
            .bytes(lease.rawKey).u32(lease.state).u32(0).u32(0).u32(0).u32(0)
        if (debug) android.util.Log.d(TAG, "lease break '${lease.file.name}' dir=${lease.isDir}")
        runCatching { sendFrame(w.buf, w.size) }
    }

    private fun close(m: Msg, cs: Compound): Reply = withOpen(m, cs, m.b + 8) { open ->
        opens.remove(open.id)
        cs.fileId = -1L
        // Wake any directory watcher that was waiting on this handle.
        pending.values.filter { it.fileId == open.id }.forEach {
            pending.remove(it.asyncId)
            asyncOut += asyncFinal(it, St.NOTIFY_CLEANUP, NOTIFY_EMPTY)
        }
        val file = open.file
        finishOpen(open)
        val w = Out(60).u16(60).u16(m.f.u16(m.b + 2) and 1).u32(0)
        if (m.f.u16(m.b + 2) and 1 != 0 && file.exists()) writeTimesSizeAttrs(w, file) else w.zeros(52)
        Reply(St.SUCCESS, w.toByteArray())
    }

    private fun finishOpen(open: Open) {
        open.closeFile()
        val path = eventPath(open.name)
        if (open.deleteOnClose) {
            touchParent(open)
            if (open.file.delete()) listener.onEvent(SmbEvent(SmbEvent.Kind.DELETE, path, client))
        } else if (!open.isDir) {
            if (open.bytesWritten > 0 || open.created) {
                listener.onEvent(SmbEvent(SmbEvent.Kind.WRITE, path, client, bytesIn = open.bytesWritten))
            } else if (open.bytesRead > 0) {
                listener.onEvent(SmbEvent(SmbEvent.Kind.READ, path, client, bytesOut = open.bytesRead))
            }
        }
    }

    private fun read(m: Msg, cs: Compound): Reply = withOpen(m, cs, m.b + 16) { open ->
        if (open.isDir) return err(St.INVALID_DEVICE_REQUEST)
        val want = m.f.u32(m.b + 4).let { if (it < 0 || it > MAX_IO) MAX_IO else it }
        val offset = m.f.u64(m.b + 8)
        if (debug) dbg = "read '${open.name}' off=$offset len=$want"
        val ch = open.channel(false)
        val body = ByteArray(16 + want)
        val bb = ByteBuffer.wrap(body, 16, want)
        var pos = offset
        while (bb.hasRemaining()) {
            val n = ch.read(bb, pos)
            if (n <= 0) break
            pos += n
        }
        val got = (pos - offset).toInt()
        if (got == 0 && want > 0) return err(St.END_OF_FILE)
        open.bytesRead += got
        body[0] = 17
        body[2] = 0x50
        body[4] = got.toByte(); body[5] = (got shr 8).toByte(); body[6] = (got shr 16).toByte(); body[7] = (got shr 24).toByte()
        Reply(St.SUCCESS, if (got == want) body else body.copyOf(16 + got))
    }

    private fun write(m: Msg, cs: Compound): Reply = withOpen(m, cs, m.b + 16) { open ->
        if (cfg.readOnly) return err(St.ACCESS_DENIED)
        if (open.isDir) return err(St.INVALID_DEVICE_REQUEST)
        val dataOff = m.o + m.f.u16(m.b + 2)
        val len = m.f.u32(m.b + 4)
        if (len < 0 || dataOff + len > m.end) return err(St.INVALID_PARAMETER)
        var pos = m.f.u64(m.b + 8)
        val ch = open.channel(true)
        val bb = ByteBuffer.wrap(m.f, dataOff, len)
        touch(open)
        while (bb.hasRemaining()) pos += ch.write(bb, pos)
        touch(open)
        open.bytesWritten += len
        Reply(St.SUCCESS, Out(17).u16(17).u16(0).u32(len).u32(0).u16(0).u16(0).u8(0).toByteArray())
    }

    private fun ioctlReply(m: Msg, ctl: Int, data: ByteArray): Reply = Reply(
        St.SUCCESS,
        Out(48 + data.size).u16(49).u16(0).u32(ctl).bytes(m.f, m.b + 8, 16)
            .u32(112).u32(0).u32(112).u32(data.size).u32(0).u32(0).bytes(data).toByteArray(),
    )

    private fun ioctl(m: Msg, cs: Compound): Reply {
        val ctl = m.f.u32(m.b + 4)
        if (debug) dbg = "ioctl ${Integer.toHexString(ctl)}"
        return when (ctl) {
            0x000900A8 -> err(St.NOT_A_REPARSE_POINT) // FSCTL_GET_REPARSE_POINT: no links or junctions here
            // FSCTL_CREATE_OR_GET_OBJECT_ID (0x900C0) is refused on purpose: answering it makes Windows
            // follow up with two more requests per file.
            0x00140204 -> { // FSCTL_VALIDATE_NEGOTIATE_INFO
                val w = Out(72).u16(49).u16(0).u32(ctl).bytes(m.f, m.b + 8, 16)
                    .u32(112).u32(0).u32(112).u32(24).u32(0).u32(0)
                    .u32(capabilities(dialect))
                    .u64(server.guid.leastSignificantBits).u64(server.guid.mostSignificantBits)
                    .u16(1).u16(dialect)
                Reply(St.SUCCESS, w.toByteArray())
            }
            0x00060194 -> err(St.NOT_FOUND) // FSCTL_DFS_GET_REFERRALS: no DFS here
            0x001401FC -> err(St.NOT_SUPPORTED) // FSCTL_QUERY_NETWORK_INTERFACE_INFO
            else -> err(St.INVALID_DEVICE_REQUEST)
        }
    }

    // ------------------------------------------------------------ directories

    private fun queryDirectory(m: Msg, cs: Compound): Reply = withOpen(m, cs, m.b + 8) { open ->
        if (!open.isDir) return err(St.INVALID_PARAMETER)
        val f = m.f
        val cls = f.u8(m.b + 2)
        val flags = f.u8(m.b + 3)
        val nameLen = f.u16(m.b + 26)
        val maxLen = f.u32(m.b + 28).let { if (it < 0 || it > MAX_IO) MAX_IO else it }
        if (open.listing == null || flags and 0x11 != 0) {
            val pattern = if (nameLen > 0) f.utf16(m.o + f.u16(m.b + 24), nameLen) else "*"
            if (debug) dbg = "qdir '${open.name}' pattern='$pattern' cls=$cls max=$maxLen"
            open.listing = list(open.file, pattern)
            open.listPos = 0
        }
        val list = open.listing!!
        if (open.listPos >= list.size) return err(if (list.isEmpty()) St.NO_SUCH_FILE else St.NO_MORE_FILES)

        val w = Out(minOf(maxLen, 1 shl 16))
        var last = -1
        while (open.listPos < list.size) {
            val (name, file) = list[open.listPos]
            val e = dirEntry(cls, name, file) ?: return err(St.INVALID_INFO_CLASS)
            if (e.isEmpty()) { // vanished since the listing was taken
                open.listPos++
                continue
            }
            val start = (w.size + 7) and 7.inv()
            if (start + e.size > maxLen) break
            w.alignTo(8)
            if (last >= 0) w.putU32(last, start - last)
            last = start
            w.bytes(e)
            open.listPos++
            if (flags and 0x2 != 0) break
        }
        if (last < 0) return err(St.INFO_LENGTH_MISMATCH)
        Reply(St.SUCCESS, Out(8 + w.size).u16(9).u16(72).u32(w.size).bytes(w.buf, 0, w.size).toByteArray())
    }

    private fun list(dir: File, rawPattern: String): List<Pair<String, File>> {
        val pattern = rawPattern.replace('<', '*').replace('>', '?').replace('"', '.')
            .let { if (it == "*.*") "*" else it }.lowercase(Locale.ROOT)
        val result = ArrayList<Pair<String, File>>()
        if (pattern.none { it == '*' || it == '?' }) {
            val child = File(dir, rawPattern)
            if (rawPattern.none { it == '/' || it == '\\' } && child.exists()) result += child.name to child
            return result
        }
        val all = pattern == "*"
        if (all || wildMatch(pattern, ".")) result += "." to dir
        if (all || wildMatch(pattern, "..")) result += ".." to dir
        dir.listFiles()?.forEach { child ->
            if (all || wildMatch(pattern, child.name.lowercase(Locale.ROOT))) result += child.name to child
        }
        return result
    }

    private fun wildMatch(p: String, s: String): Boolean {
        var pi = 0
        var si = 0
        var star = -1
        var mark = 0
        while (si < s.length) {
            if (pi < p.length && (p[pi] == '?' || p[pi] == s[si])) {
                pi++; si++
            } else if (pi < p.length && p[pi] == '*') {
                star = pi++; mark = si
            } else if (star >= 0) {
                pi = star + 1; si = ++mark
            } else {
                return false
            }
        }
        while (pi < p.length && p[pi] == '*') pi++
        return pi == p.length
    }

    private fun dirEntry(cls: Int, name: String, file: File): ByteArray? {
        val nb = name.utf16()
        val w = Out(112 + nb.size).u32(0).u32(0)
        if (cls == 12) return w.u32(nb.size).bytes(nb).toByteArray() // FileNamesInformation
        val hidden = name.length > 1 && name != ".." && name.startsWith(".")
        val mt = meta(file) ?: return ByteArray(0)
        val isDir = mt.isDir
        val size = if (isDir) 0L else mt.size
        val t = fileTime(mt.mtimeMs)
        w.u64(t).u64(t).u64(t).u64(t).u64(size).u64(alloc(size))
            .u32((if (isDir) 0x10 else 0x20) or (if (hidden) 0x2 else 0)).u32(nb.size)
        when (cls) {
            1 -> {}                                                         // FileDirectoryInformation
            2 -> w.u32(0)                                                   // FileFullDirectoryInformation
            3 -> w.u32(0).u8(0).u8(0).zeros(24)                             // FileBothDirectoryInformation
            37 -> w.u32(0).u8(0).u8(0).zeros(24).u16(0).u64(fileIndex(file)) // FileIdBothDirectoryInformation
            38 -> w.u32(0).u32(0).u64(fileIndex(file))                      // FileIdFullDirectoryInformation
            else -> return null
        }
        return w.bytes(nb).toByteArray()
    }

    private fun changeNotify(m: Msg, cs: Compound): Reply = withOpen(m, cs, m.b + 8) { open ->
        if (!open.isDir) return err(St.INVALID_PARAMETER)
        if (pending.size >= 64) return err(St.NOT_SUPPORTED)
        // We never report changes; the request just stays pending until cancelled or closed.
        val p = PendingNotify(nextAsyncId++, m.mid, m.sessionId, open.id, m.signed)
        pending[p.asyncId] = p
        Reply(St.PENDING, ERROR_BODY, asyncId = p.asyncId)
    }

    private fun cancel(m: Msg) {
        val p = if (m.flags and FLAG_ASYNC != 0) pending[m.f.u64(m.o + 32)]
        else pending.values.firstOrNull { it.mid == m.mid }
        p ?: return
        pending.remove(p.asyncId)
        asyncOut += asyncFinal(p, St.CANCELLED, ERROR_BODY)
    }

    private fun asyncFinal(p: PendingNotify, status: Int, body: ByteArray): ByteArray {
        val w = Out(64 + body.size)
        writeHeader(w, Cmd.CHANGE_NOTIFY, status, 0, FLAG_RESPONSE or FLAG_ASYNC, p.mid, 0, p.sessionId, 0, p.asyncId)
        w.bytes(body)
        val bytes = w.toByteArray()
        val key = sessions[p.sessionId]?.key
        if (p.signed && key != null) sign(bytes, 0, bytes.size, key)
        return bytes
    }

    // ------------------------------------------------------------ query info

    private fun queryInfo(m: Msg, cs: Compound): Reply = withOpen(m, cs, m.b + 24) { open ->
        val type = m.f.u8(m.b + 2)
        val cls = m.f.u8(m.b + 3)
        val maxLen = m.f.u32(m.b + 4)
        if (debug) dbg = "qinfo '${open.name}' type=$type cls=$cls"
        val data = when (type) {
            1 -> fileInfo(cls, open) ?: return err(St.INVALID_INFO_CLASS)
            2 -> fsInfo(cls) ?: return err(St.INVALID_INFO_CLASS)
            3 -> SECURITY_DESCRIPTOR
            else -> return err(St.NOT_SUPPORTED)
        }
        val overflow = maxLen in 0 until data.size
        val n = if (overflow) maxLen else data.size
        val w = Out(8 + n + 1).u16(9).u16(72).u32(n).bytes(data, 0, n)
        if (n == 0) w.u8(0)
        Reply(if (overflow) St.BUFFER_OVERFLOW else St.SUCCESS, w.toByteArray())
    }

    private fun fileInfo(cls: Int, open: Open): ByteArray? {
        val file = open.file
        val mt = meta(file) ?: Meta(open.isDir, 0, 0)
        val isDir = mt.isDir
        val size = if (isDir) 0L else mt.size
        val t = fileTime(mt.mtimeMs)
        val attrs = attrs(file, isDir)
        val w = Out(128)
        fun basic() = w.u64(t).u64(t).u64(t).u64(t).u32(attrs).u32(0)
        fun standard() = w.u64(alloc(size)).u64(size).u32(1).u8(if (open.deleteOnClose) 1 else 0).u8(if (isDir) 1 else 0).u16(0)
        fun name() = ("\\" + open.name).utf16().let { w.u32(it.size).bytes(it) }
        when (cls) {
            4 -> basic()
            5 -> standard()
            6 -> w.u64(fileIndex(file))
            7 -> w.u32(0)
            8 -> w.u32(0x001F01FF)
            9, 48 -> name()
            14 -> w.u64(0)
            16 -> w.u32(0)
            17 -> w.u32(0)
            18 -> {
                basic(); standard()
                w.u64(fileIndex(file)).u32(0).u32(0x001F01FF).u64(0).u32(0).u32(0)
                name()
            }
            22 -> if (!isDir) {
                val n = "::\$DATA".utf16()
                w.u32(0).u32(n.size).u64(size).u64(alloc(size)).bytes(n)
            }
            34 -> w.u64(t).u64(t).u64(t).u64(t).u64(alloc(size)).u64(size).u32(attrs).u32(0)
            35 -> w.u32(attrs).u32(0)
            59 -> w.u64(VOLUME_SERIAL.toLong()).u64(fileIndex(file)).u64(0)
            else -> return null
        }
        return w.toByteArray()
    }

    private fun fsInfo(cls: Int): ByteArray? {
        val w = Out(64)
        when (cls) {
            1 -> {
                val label = cfg.shareName.utf16()
                w.u64(fileTime(server.startTime)).u32(VOLUME_SERIAL).u32(label.size).u8(0).u8(0).bytes(label)
            }
            3, 7 -> {
                val stat = runCatching { StatFs(root.path) }.getOrNull()
                val total = (stat?.totalBytes ?: 0L) / 4096
                val free = (stat?.availableBytes ?: 0L) / 4096
                w.u64(total).u64(free)
                if (cls == 7) w.u64(free)
                w.u32(8).u32(512)
            }
            4 -> w.u32(7).u32(0)
            5 -> {
                val fs = "NTFS".utf16()
                // CASE_PRESERVED_NAMES | UNICODE_ON_DISK; no named streams.
                w.u32(0x6).u32(255).u32(fs.size).bytes(fs)
            }
            11 -> w.u32(512).u32(4096).u32(4096).u32(4096).u32(0).u32(0).u32(0)
            else -> return null
        }
        return w.toByteArray()
    }

    // ------------------------------------------------------------ set info

    private fun setInfo(m: Msg, cs: Compound): Reply = withOpen(m, cs, m.b + 16) { open ->
        val f = m.f
        val type = f.u8(m.b + 2)
        val cls = f.u8(m.b + 3)
        val len = f.u32(m.b + 4)
        val d = m.o + f.u16(m.b + 8)
        if (len < 0 || d + len > m.end) return err(St.INVALID_PARAMETER)
        if (cfg.readOnly) return err(St.ACCESS_DENIED)
        if (type == 3) return OK2 // security descriptors are accepted and ignored
        if (type != 1) return err(St.NOT_SUPPORTED)
        touch(open)
        when (cls) {
            4 -> { // FileBasicInformation
                val lastWrite = f.u64(d + 16)
                if (lastWrite > 0) open.file.setLastModified(lastWrite / 10000 - EPOCH_DIFF_MS)
            }
            10, 65 -> return rename(open, f, d, len)
            13 -> return setDelete(open, f.u8(d) != 0)
            64 -> return setDelete(open, f.u32(d) and 1 != 0)
            19 -> { // FileAllocationInformation: shrinking the allocation truncates (how Windows empties a file)
                if (!open.isDir) {
                    val newAlloc = f.u64(d)
                    if (newAlloc >= 0 && newAlloc < open.file.length()) open.channel(true).truncate(newAlloc)
                }
            }
            20 -> { // FileEndOfFileInformation
                if (open.isDir) return err(St.INVALID_DEVICE_REQUEST)
                val newLen = f.u64(d)
                if (newLen < 0) return err(St.INVALID_PARAMETER)
                val ch = open.channel(true)
                if (newLen < ch.size()) ch.truncate(newLen) else if (newLen > ch.size()) open.raf!!.setLength(newLen)
            }
            14, 16 -> {}
            else -> return err(St.INVALID_INFO_CLASS)
        }
        OK2
    }

    private fun setDelete(open: Open, delete: Boolean): Reply {
        if (delete) {
            if (open.file == root) return err(St.ACCESS_DENIED)
            if (open.isDir && open.file.list()?.isNotEmpty() == true) return err(St.DIRECTORY_NOT_EMPTY)
        }
        open.deleteOnClose = delete
        return OK2
    }

    private fun rename(open: Open, f: ByteArray, d: Int, len: Int): Reply {
        if (len < 20 || open.file == root) return err(St.ACCESS_DENIED)
        val replace = f.u8(d) and 1 != 0
        val nameLen = f.u32(d + 16)
        if (nameLen < 0 || 20 + nameLen > len) return err(St.INVALID_PARAMETER)
        val newName = f.utf16(d + 20, nameLen).trim('\\')
        if (newName.isEmpty() || newName.contains(':')) return err(St.OBJECT_NAME_INVALID)
        val target = resolve(newName) ?: return err(St.OBJECT_NAME_INVALID)
        if (target.parentFile?.isDirectory != true) return err(St.OBJECT_PATH_NOT_FOUND)
        val sameFile = runCatching { target.canonicalPath == open.file.canonicalPath }.getOrDefault(false)
        if (target.exists() && !sameFile) {
            if (!replace) return err(St.OBJECT_NAME_COLLISION)
            if (target.isDirectory || !target.delete()) return err(St.ACCESS_DENIED)
        }
        open.closeFile()
        touchParent(open)
        if (!open.file.renameTo(target)) return err(St.ACCESS_DENIED)
        val from = eventPath(open.name)
        // A renamed file or folder keeps no lease: the client asks again under the new name.
        val stale = synchronized(leases) { leases.values.filter { it.file == open.file || it.file.path.startsWith(open.file.path + "/") } }
        open.file = target
        open.name = newName
        stale.forEach(::breakLease)
        touchParent(open)
        listener.onEvent(SmbEvent(SmbEvent.Kind.RENAME, from, client))
        return OK2
    }

    // ------------------------------------------------------------ helpers

    /** Type, size and modified time in one system call (File.isDirectory/length/lastModified need three). */
    private fun meta(file: File): Meta? = try {
        val st = android.system.Os.stat(file.path)
        val ms = st.st_mtime * 1000L + if (android.os.Build.VERSION.SDK_INT >= 27) st.st_mtim.tv_nsec / 1_000_000L else 0L
        Meta((st.st_mode and 0xF000) == 0x4000, st.st_size, ms)
    } catch (_: Exception) {
        null
    }

    private fun attrs(file: File, isDir: Boolean): Int {
        var a = if (isDir) 0x10 else 0x20
        if (file != root && file.name.startsWith(".")) a = a or 0x2
        return a
    }

    private fun fileIndex(file: File): Long {
        var h = 1125899906842597L
        for (c in file.path) h = 31 * h + c.code
        return h and Long.MAX_VALUE
    }

    companion object {
        private val ERROR_BODY = byteArrayOf(9, 0, 0, 0, 0, 0, 0, 0, 0)
        private val BODY4 = byteArrayOf(4, 0, 0, 0)
        private val OK2 = Reply(St.SUCCESS, byteArrayOf(2, 0))
        private val NOTIFY_EMPTY = byteArrayOf(9, 0, 72, 0, 0, 0, 0, 0, 0)
        private const val VOLUME_SERIAL = 0x50444156 // "PDAV"
        private const val TAG = "PocketSMB"
        private val NO_BYTES = ByteArray(0)
        private const val MAX_LEASES = 2000
        private const val LEASE_POLL_MS = 1000L
        private const val FILE_LEASE_POLL_MS = 5000L

        /** Self-relative security descriptor with a NULL DACL: everyone has full access. */
        private val SECURITY_DESCRIPTOR = Out(20).u8(1).u8(0).u16(0x8004).u32(0).u32(0).u32(0).u32(0).toByteArray()

        private fun fileTime(ms: Long) = (ms + EPOCH_DIFF_MS) * 10000L
        private fun alloc(size: Long) = (size + 4095) and 4095L.inv()
    }
}
