package com.pocketdav.app.server

import android.os.StatFs
import android.util.Log
import android.webkit.MimeTypeMap
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * WebDAV class 1 + 2 request handler, tuned for the Windows Mini-Redirector (WebClient),
 * which is what File Explorer uses for "Map network drive".
 */
class DavHandler(
    private val config: ServerConfig,
    private val listener: DavListener,
) {
    private val root: File = config.root.canonicalFile
    private val rootPath = root.path
    private val rootDisplayName: String =
        if (runCatching { android.os.Environment.getExternalStorageDirectory().canonicalPath }.getOrNull() == rootPath) "Phone storage"
        else root.name.ifEmpty { "PocketDAV" }
    private val auth: DavAuth? =
        if (config.requireAuth && config.username.isNotEmpty()) DavAuth(config.username, config.password) else null

    /** Lock token -> lock. Locks are advisory: Windows needs them to open files for writing. */
    private val locks = ConcurrentHashMap<String, ActiveLock>()
    private val ids = AtomicLong()

    private class Counter {
        var bytesIn = 0L
        var bytesOut = 0L
    }

    suspend fun handle(call: ApplicationCall) {
        val started = System.currentTimeMillis()
        val method = call.request.httpMethod.value.uppercase(Locale.ROOT)
        val path = DavPaths.decode(call.request.path())
        val counter = Counter()
        try {
            call.response.header("DAV", "1, 2")
            call.response.header("MS-Author-Via", "DAV")
            call.response.header(HttpHeaders.Server, "PocketDAV")

            if (auth != null && method != "OPTIONS") {
                val result = auth.check(call.request.header(HttpHeaders.Authorization), method)
                if (result != DavAuth.Result.OK) {
                    auth.challenges(stale = result == DavAuth.Result.STALE)
                        .forEach { call.response.headers.append(HttpHeaders.WWWAuthenticate, it) }
                    call.respondText("Sign-in required", status = HttpStatusCode.Unauthorized)
                    return
                }
            }

            val segments = DavPaths.segments(path)
            val file = segments?.let(::resolve)
            if (segments == null || file == null) {
                call.respondText("Forbidden path", status = HttpStatusCode.Forbidden)
                return
            }

            when (method) {
                "OPTIONS" -> options(call)
                "PROPFIND" -> propfind(call, file, segments)
                "PROPPATCH" -> proppatch(call, file, segments)
                "GET" -> get(call, file, segments, counter, headOnly = false)
                "HEAD" -> get(call, file, segments, counter, headOnly = true)
                "PUT" -> put(call, file, counter)
                "DELETE" -> delete(call, file)
                "MKCOL" -> mkcol(call, file)
                "COPY" -> copyOrMove(call, file, move = false)
                "MOVE" -> copyOrMove(call, file, move = true)
                "LOCK" -> lock(call, file, segments)
                "UNLOCK" -> unlock(call)
                else -> {
                    call.response.header(HttpHeaders.Allow, ALLOW)
                    call.respond(HttpStatusCode.MethodNotAllowed)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // Client disconnected or storage error.
            Log.w(TAG, "$method $path failed: ${e.message}")
            runCatching { call.respondText("I/O error: ${e.message}", status = HttpStatusCode.InternalServerError) }
        } catch (e: Throwable) {
            Log.e(TAG, "$method $path crashed", e)
            runCatching { call.respondText("Server error: ${e.message}", status = HttpStatusCode.InternalServerError) }
        } finally {
            listener.onRequest(
                RequestEvent(
                    id = ids.incrementAndGet(),
                    time = started,
                    method = method,
                    path = path,
                    status = call.response.status()?.value ?: 0,
                    client = runCatching { call.request.origin.remoteHost }.getOrDefault("?"),
                    bytesIn = counter.bytesIn,
                    bytesOut = counter.bytesOut,
                    durationMs = System.currentTimeMillis() - started,
                ),
            )
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun resolve(segments: List<String>): File? {
        val f = segments.fold(root) { acc, s -> File(acc, s) }
        // Guard against symlinks pointing outside of the shared folder.
        val canonical = runCatching { f.canonicalPath }.getOrNull() ?: return null
        return if (canonical == rootPath || canonical.startsWith(rootPath + File.separator)) f else null
    }

    private fun isRoot(file: File) = runCatching { file.canonicalPath == rootPath }.getOrDefault(false)

    private suspend fun forbiddenIfReadOnly(call: ApplicationCall): Boolean {
        if (!config.readOnly) return false
        call.respondText("This share is read-only", status = HttpStatusCode.Forbidden)
        return true
    }

    private fun mimeType(file: File): String {
        val ext = file.extension.lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun etag(file: File) = "\"${file.lastModified().toString(16)}-${file.length().toString(16)}\""

    private suspend fun respondXml(call: ApplicationCall, status: HttpStatusCode, body: String) {
        call.respondText(
            DavXml.HEADER + body,
            ContentType.Application.Xml.withCharset(Charsets.UTF_8),
            status,
        )
    }

    // ---------------------------------------------------------------- OPTIONS

    private suspend fun options(call: ApplicationCall) {
        call.response.header(HttpHeaders.Allow, ALLOW)
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        call.respond(HttpStatusCode.OK)
    }

    // ---------------------------------------------------------------- PROPFIND

    private suspend fun propfind(call: ApplicationCall, file: File, segments: List<String>) {
        if (!file.exists()) {
            call.respond(HttpStatusCode.NotFound)
            return
        }
        val request = DavXml.parsePropfind(call.receiveText())
        val depth = call.request.header("Depth")?.trim()?.lowercase(Locale.ROOT) ?: "infinity"
        val stat = withContext(Dispatchers.IO) { runCatching { StatFs(rootPath) }.getOrNull() }

        val body = withContext(Dispatchers.IO) {
            buildString(4096) {
                append("<D:multistatus xmlns:D=\"DAV:\">")
                val selfHref = DavPaths.href(segments, file.isDirectory)
                appendResponse(this, file, selfHref, request, stat)
                // "infinity" is treated as depth 1 — recursive listings are never needed by Explorer.
                if (file.isDirectory && depth != "0") {
                    file.listFiles()?.sortedBy { it.name.lowercase(Locale.ROOT) }?.forEach { child ->
                        val href = DavPaths.href(segments + child.name, child.isDirectory)
                        appendResponse(this, child, href, request, stat)
                    }
                }
                append("</D:multistatus>")
            }
        }
        respondXml(call, HttpStatusCode.MultiStatus, body)
    }

    private fun appendResponse(sb: StringBuilder, file: File, href: String, request: PropfindRequest, stat: StatFs?) {
        val isDir = file.isDirectory
        sb.append("<D:response><D:href>").append(DavXml.esc(href)).append("</D:href>")
        when (request) {
            is PropfindRequest.PropNames -> {
                sb.append("<D:propstat><D:prop>")
                allPropNames(isDir).forEach { sb.append(DavXml.element(it)) }
                sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>")
            }
            else -> {
                val names = if (request is PropfindRequest.Props) request.names else allPropNames(isDir)
                val found = StringBuilder()
                val missing = StringBuilder()
                for (name in names) {
                    val value = propValue(file, isDir, name, stat)
                    if (value != null) found.append(DavXml.element(name, value))
                    else missing.append(DavXml.element(name))
                }
                if (found.isNotEmpty()) {
                    sb.append("<D:propstat><D:prop>").append(found)
                        .append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>")
                }
                if (missing.isNotEmpty()) {
                    sb.append("<D:propstat><D:prop>").append(missing)
                        .append("</D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>")
                }
            }
        }
        sb.append("</D:response>")
    }

    private fun allPropNames(isDir: Boolean): List<PropName> = if (isDir) DIR_PROPS else FILE_PROPS

    /** Returns the inner XML of a property, "" for an empty-but-present property, or null when unknown. */
    private fun propValue(file: File, isDir: Boolean, name: PropName, stat: StatFs?): String? {
        if (name.ns == PropName.MS) {
            return when (name.name) {
                "Win32FileAttributes" -> {
                    var attr = if (isDir) 0x10 else 0x20
                    if (file.name.startsWith(".")) attr = attr or 0x02
                    if (config.readOnly) attr = attr or 0x01
                    "%08X".format(attr)
                }
                "Win32LastModifiedTime", "Win32LastAccessTime", "Win32CreationTime" -> DavPaths.httpDate(file.lastModified())
                else -> null
            }
        }
        if (name.ns != PropName.DAV) return null
        return when (name.name) {
            "displayname" -> DavXml.esc(if (isRoot(file)) rootDisplayName else file.name)
            "resourcetype" -> if (isDir) "<D:collection/>" else ""
            "getcontentlength" -> if (isDir) null else file.length().toString()
            "getcontenttype" -> if (isDir) "httpd/unix-directory" else DavXml.esc(mimeType(file))
            "getetag" -> if (isDir) null else DavXml.esc(etag(file))
            "getlastmodified" -> DavPaths.httpDate(file.lastModified())
            "creationdate" -> DavPaths.isoDate(file.lastModified())
            "quota-available-bytes" -> stat?.availableBytes?.toString()
            "quota-used-bytes" -> stat?.let { (it.totalBytes - it.availableBytes).toString() }
            "supportedlock" -> DavXml.SUPPORTED_LOCK
            "lockdiscovery" -> ""
            "iscollection" -> if (isDir) "1" else "0"
            "ishidden" -> if (file.name.startsWith(".")) "1" else "0"
            "isreadonly" -> if (config.readOnly) "1" else "0"
            else -> null
        }
    }

    // ---------------------------------------------------------------- PROPPATCH

    private suspend fun proppatch(call: ApplicationCall, file: File, segments: List<String>) {
        if (forbiddenIfReadOnly(call)) return
        if (!file.exists()) {
            call.respond(HttpStatusCode.NotFound)
            return
        }
        val ops = DavXml.parsePropPatch(call.receiveText())
        // Windows sets its Win32 timestamps after every upload; honour the modification time.
        ops.firstOrNull {
            it.value != null && (
                (it.name.ns == PropName.MS && it.name.name == "Win32LastModifiedTime") ||
                    (it.name.ns == PropName.DAV && it.name.name == "getlastmodified")
                )
        }?.value?.let(DavPaths::parseHttpDate)?.let { file.setLastModified(it) }

        val body = buildString {
            append("<D:multistatus xmlns:D=\"DAV:\"><D:response><D:href>")
            append(DavXml.esc(DavPaths.href(segments, file.isDirectory)))
            append("</D:href><D:propstat><D:prop>")
            ops.forEach { append(DavXml.element(it.name)) }
            append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>")
        }
        respondXml(call, HttpStatusCode.MultiStatus, body)
    }

    // ---------------------------------------------------------------- GET / HEAD

    private suspend fun get(call: ApplicationCall, file: File, segments: List<String>, counter: Counter, headOnly: Boolean) {
        if (!file.exists()) {
            call.respond(HttpStatusCode.NotFound)
            return
        }
        if (file.isDirectory) {
            if (headOnly) {
                call.respond(HttpStatusCode.OK)
            } else {
                val html = withContext(Dispatchers.IO) { directoryHtml(file, segments) }
                counter.bytesOut += html.length
                call.respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8))
            }
            return
        }

        if (!headOnly && call.request.queryParameters.contains("play") && mediaKind(file) != null) {
            val html = playerHtml(file, segments)
            counter.bytesOut += html.length
            call.respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8))
            return
        }

        val length = file.length()
        val contentType = ContentType.parse(mimeType(file))
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        call.response.header(HttpHeaders.ETag, etag(file))
        call.response.header(HttpHeaders.LastModified, DavPaths.httpDate(file.lastModified()))

        var start = 0L
        var end = length - 1
        var status = HttpStatusCode.OK
        val rangeHeader = call.request.header(HttpHeaders.Range)
        if (rangeHeader != null && length > 0) {
            val range = parseRange(rangeHeader, length)
            if (range == null) {
                call.response.header(HttpHeaders.ContentRange, "bytes */$length")
                call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                return
            }
            start = range.first
            end = range.last
            status = HttpStatusCode.PartialContent
            call.response.header(HttpHeaders.ContentRange, "bytes $start-$end/$length")
        }
        val count = if (length == 0L) 0L else end - start + 1

        if (headOnly) {
            call.respond(object : OutgoingContent.NoContent() {
                override val contentLength: Long = count
                override val contentType: ContentType = contentType
                override val status: HttpStatusCode = status
            })
            return
        }

        call.respondOutputStream(contentType, status, count) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(BUFFER)
                var remaining = count
                while (remaining > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n < 0) break
                    write(buf, 0, n)
                    remaining -= n
                    counter.bytesOut += n
                }
            }
        }
    }

    /** Parses a single "bytes=a-b" range. Multi-range requests are served as their first range. */
    private fun parseRange(header: String, length: Long): LongRange? {
        val spec = header.trim().removePrefix("bytes=").substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        return when {
            a.isEmpty() -> {
                val suffix = b.toLongOrNull() ?: return null
                if (suffix <= 0) return null
                maxOf(0, length - suffix)..(length - 1)
            }
            else -> {
                val s = a.toLongOrNull() ?: return null
                val e = if (b.isEmpty()) length - 1 else (b.toLongOrNull() ?: return null).coerceAtMost(length - 1)
                if (s >= length || s > e) null else s..e
            }
        }
    }

    private fun directoryHtml(dir: File, segments: List<String>): String {
        val title = DavXml.esc("/" + segments.joinToString("/"))
        val items = dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) })).orEmpty()
        return buildString {
            append("<!doctype html><html><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>")
            append("<title>PocketDAV ").append(title).append("</title><style>")
            append("body{font-family:system-ui,sans-serif;max-width:860px;margin:24px auto;padding:0 16px;color:#1b1c1f;background:#f7f8fc}")
            append("h1{font-size:20px;font-weight:600}a{color:#2456c7;text-decoration:none}a:hover{text-decoration:underline}")
            append("li{list-style:none;padding:10px 12px;border-radius:10px;background:#fff;margin:6px 0;display:flex;justify-content:space-between;gap:12px}")
            append("ul{padding:0}span{color:#6b6f78;font-size:13px;white-space:nowrap}")
            append("@media(prefers-color-scheme:dark){body{background:#121316;color:#e3e3e8}li{background:#1d1f24}a{color:#9ab8ff}}")
            append("</style></head><body><h1>📁 ").append(title).append("</h1><ul>")
            if (segments.isNotEmpty()) {
                append("<li><a href='").append(DavXml.esc(DavPaths.href(segments.dropLast(1), true))).append("'>⬆ Parent folder</a></li>")
            }
            for (f in items) {
                val raw = DavPaths.href(segments + f.name, f.isDirectory)
                val kind = if (f.isDirectory) null else mediaKind(f)
                // Media opens in a streaming player page; everything else is a direct link.
                val href = DavXml.esc(if (kind != null) "$raw?play" else raw)
                val icon = when {
                    f.isDirectory -> "📁"
                    kind == "video" -> "🎬"
                    kind == "audio" -> "🎵"
                    kind == "image" -> "🖼️"
                    else -> "📄"
                }
                append("<li><a href='").append(href).append("'>")
                append(icon).append(' ').append(DavXml.esc(f.name)).append("</a><span>")
                append(if (f.isDirectory) "" else humanSize(f.length())).append("</span></li>")
            }
            append("</ul></body></html>")
        }
    }

    /** "video", "audio", "image" or null, based on the file's MIME type. */
    private fun mediaKind(file: File): String? {
        val mime = mimeType(file)
        return when {
            mime.startsWith("video/") -> "video"
            mime.startsWith("audio/") -> "audio"
            mime.startsWith("image/") -> "image"
            else -> null
        }
    }

    /**
     * A page that plays a media file straight from the server. Browsers fetch video with HTTP
     * Range requests, so playback starts at once and seeking jumps anywhere — unlike the Windows
     * mapped drive, which downloads the whole file before an app can read it.
     */
    private fun playerHtml(file: File, segments: List<String>): String {
        val src = DavXml.esc(DavPaths.href(segments, false))
        val back = DavXml.esc(DavPaths.href(segments.dropLast(1), true))
        val name = DavXml.esc(file.name)
        val mime = DavXml.esc(mimeType(file))
        val media = when (mediaKind(file)) {
            "video" -> "<video src='$src' controls autoplay playsinline preload='auto'></video>"
            "audio" -> "<audio src='$src' controls autoplay preload='auto'></audio>"
            else -> "<img src='$src' alt='$name'>"
        }
        return buildString {
            append("<!doctype html><html><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>")
            append("<title>").append(name).append("</title><style>")
            append("html,body{margin:0;height:100%;background:#0d0e11;color:#e3e3e8;font-family:system-ui,sans-serif}")
            append("body{display:flex;flex-direction:column}")
            append("header{display:flex;align-items:center;gap:16px;padding:12px 16px;flex-wrap:wrap}")
            append("header a{color:#9ab8ff;text-decoration:none;white-space:nowrap}")
            append("h1{font-size:16px;font-weight:600;margin:0;flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}")
            append("main{flex:1;display:flex;align-items:center;justify-content:center;min-height:0;padding:0 8px}")
            append("video,img{max-width:100%;max-height:calc(100vh - 110px);border-radius:8px;background:#000}")
            append("audio{width:min(640px,100%)}")
            append("p{margin:0;padding:10px 16px 14px;color:#8d9099;font-size:13px}")
            append("#err{display:none;color:#ffb4ab}")
            append("</style></head><body><header><a href='").append(back).append("'>← Back</a>")
            append("<h1>").append(name).append("</h1>")
            append("<a href='").append(src).append("' download>Download</a></header>")
            append("<main>").append(media).append("</main>")
            append("<p id=err>This browser can't play this format (").append(mime)
            append("). Copy the page address without “?play” into VLC → Media → Open Network Stream.</p>")
            append("<script>var m=document.querySelector('video,audio');")
            append("if(m)m.addEventListener('error',function(){document.getElementById('err').style.display='block'});</script>")
            append("</body></html>")
        }
    }

    // ---------------------------------------------------------------- PUT

    private suspend fun put(call: ApplicationCall, file: File, counter: Counter) {
        if (forbiddenIfReadOnly(call)) return
        if (file.isDirectory) {
            call.respond(HttpStatusCode.MethodNotAllowed)
            return
        }
        val parent = file.parentFile
        if (parent == null || !parent.isDirectory) {
            call.respond(HttpStatusCode.Conflict)
            return
        }
        val existed = file.exists()
        val channel = call.receiveChannel()
        withContext(Dispatchers.IO) {
            channel.toInputStream().use { input ->
                FileOutputStream(file).use { out ->
                    val buf = ByteArray(BUFFER)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        counter.bytesIn += n
                    }
                }
            }
        }
        call.response.header(HttpHeaders.ETag, etag(file))
        call.respond(if (existed) HttpStatusCode.NoContent else HttpStatusCode.Created)
    }

    // ---------------------------------------------------------------- DELETE

    private suspend fun delete(call: ApplicationCall, file: File) {
        if (forbiddenIfReadOnly(call)) return
        if (isRoot(file)) {
            call.respond(HttpStatusCode.Forbidden)
            return
        }
        if (!file.exists()) {
            call.respond(HttpStatusCode.NotFound)
            return
        }
        val ok = withContext(Dispatchers.IO) { file.deleteRecursively() }
        dropLocksUnder(file)
        call.respond(if (ok) HttpStatusCode.NoContent else HttpStatusCode.Forbidden)
    }

    // ---------------------------------------------------------------- MKCOL

    private suspend fun mkcol(call: ApplicationCall, file: File) {
        if (forbiddenIfReadOnly(call)) return
        if (call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()?.let { it > 0 } == true) {
            call.respond(HttpStatusCode.UnsupportedMediaType)
            return
        }
        when {
            file.exists() -> call.respond(HttpStatusCode.MethodNotAllowed)
            file.parentFile?.isDirectory != true -> call.respond(HttpStatusCode.Conflict)
            file.mkdir() -> call.respond(HttpStatusCode.Created)
            else -> call.respond(HttpStatusCode.Forbidden)
        }
    }

    // ---------------------------------------------------------------- COPY / MOVE

    private suspend fun copyOrMove(call: ApplicationCall, source: File, move: Boolean) {
        if (forbiddenIfReadOnly(call)) return
        if (!source.exists()) {
            call.respond(HttpStatusCode.NotFound)
            return
        }
        if (move && isRoot(source)) {
            call.respond(HttpStatusCode.Forbidden)
            return
        }
        val destHeader = call.request.header("Destination")
        if (destHeader.isNullOrBlank()) {
            call.respondText("Missing Destination header", status = HttpStatusCode.BadRequest)
            return
        }
        val destSegments = DavPaths.segments(DavPaths.destinationPath(destHeader))
        val dest = destSegments?.let(::resolve)
        if (dest == null) {
            call.respond(HttpStatusCode.Forbidden)
            return
        }
        val srcCanon = source.canonicalPath
        val dstCanon = dest.canonicalPath
        if (srcCanon == dstCanon || dstCanon.startsWith(srcCanon + File.separator)) {
            call.respond(HttpStatusCode.Forbidden)
            return
        }
        if (dest.parentFile?.isDirectory != true) {
            call.respond(HttpStatusCode.Conflict)
            return
        }
        val overwrite = !call.request.header("Overwrite").equals("F", ignoreCase = true)
        val existed = dest.exists()
        if (existed && !overwrite) {
            call.respond(HttpStatusCode.PreconditionFailed)
            return
        }
        val shallow = call.request.header("Depth")?.trim() == "0"

        val ok = withContext(Dispatchers.IO) {
            if (existed && !dest.deleteRecursively()) return@withContext false
            if (move) {
                source.renameTo(dest) || (source.copyRecursively(dest, overwrite = true) && source.deleteRecursively())
            } else if (source.isDirectory && shallow) {
                dest.mkdir()
            } else {
                source.copyRecursively(dest, overwrite = true)
            }
        }
        if (move) dropLocksUnder(source)
        call.respond(
            when {
                !ok -> HttpStatusCode.InternalServerError
                existed -> HttpStatusCode.NoContent
                else -> HttpStatusCode.Created
            },
        )
    }

    // ---------------------------------------------------------------- LOCK / UNLOCK

    private suspend fun lock(call: ApplicationCall, file: File, segments: List<String>) {
        if (forbiddenIfReadOnly(call)) return
        purgeExpiredLocks()
        val href = DavPaths.href(segments, file.isDirectory)
        val timeout = parseTimeout(call.request.header("Timeout"))
        val body = call.receiveText()
        val info = DavXml.parseLockInfo(body)

        if (info == null) {
            // Lock refresh: token comes in the If header.
            val token = TOKEN.find(call.request.header("If").orEmpty())?.groupValues?.get(1)
            val existing = token?.let { locks[it] }
            if (existing == null) {
                call.respond(HttpStatusCode.PreconditionFailed)
                return
            }
            existing.expiresAt = System.currentTimeMillis() + timeout * 1000
            respondXml(call, HttpStatusCode.OK, "<D:prop xmlns:D=\"DAV:\">${DavXml.lockDiscovery(existing, href)}</D:prop>")
            return
        }

        var status = HttpStatusCode.OK
        if (!file.exists()) {
            // Lock on an unmapped URL creates an empty resource (RFC 4918 §9.10.4).
            if (file.parentFile?.isDirectory != true) {
                call.respond(HttpStatusCode.Conflict)
                return
            }
            withContext(Dispatchers.IO) { file.createNewFile() }
            status = HttpStatusCode.Created
        }
        val lock = ActiveLock(
            token = "opaquelocktoken:${UUID.randomUUID()}",
            path = file.canonicalPath,
            exclusive = info.exclusive,
            owner = info.owner,
            depthInfinity = call.request.header("Depth")?.trim() != "0",
            expiresAt = System.currentTimeMillis() + timeout * 1000,
        )
        locks[lock.token] = lock
        call.response.header("Lock-Token", "<${lock.token}>")
        respondXml(call, status, "<D:prop xmlns:D=\"DAV:\">${DavXml.lockDiscovery(lock, href)}</D:prop>")
    }

    private suspend fun unlock(call: ApplicationCall) {
        val token = call.request.header("Lock-Token")?.trim()?.removePrefix("<")?.removeSuffix(">")
        if (token != null) locks.remove(token)
        call.respond(HttpStatusCode.NoContent)
    }

    private fun parseTimeout(header: String?): Long {
        val seconds = header?.split(',')?.firstNotNullOfOrNull {
            val t = it.trim()
            if (t.startsWith("Second-", ignoreCase = true)) t.substring(7).toLongOrNull() else null
        } ?: DEFAULT_LOCK_SECONDS
        return seconds.coerceIn(60, MAX_LOCK_SECONDS)
    }

    private fun purgeExpiredLocks() {
        val now = System.currentTimeMillis()
        locks.values.removeIf { it.expiresAt < now }
    }

    private fun dropLocksUnder(file: File) {
        val p = runCatching { file.canonicalPath }.getOrNull() ?: return
        locks.values.removeIf { it.path == p || it.path.startsWith(p + File.separator) }
    }

    companion object {
        private const val TAG = "PocketDAV"
        private const val BUFFER = 256 * 1024
        private const val DEFAULT_LOCK_SECONDS = 3600L
        private const val MAX_LOCK_SECONDS = 7L * 24 * 3600
        private const val ALLOW =
            "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, PROPPATCH, MKCOL, COPY, MOVE, LOCK, UNLOCK"
        private val TOKEN = Regex("<(opaquelocktoken:[^>]+)>")

        private val COMMON_PROPS = listOf(
            PropName.dav("displayname"),
            PropName.dav("resourcetype"),
            PropName.dav("getlastmodified"),
            PropName.dav("creationdate"),
            PropName.dav("supportedlock"),
            PropName.dav("lockdiscovery"),
        )
        private val FILE_PROPS = COMMON_PROPS + listOf(
            PropName.dav("getcontentlength"),
            PropName.dav("getcontenttype"),
            PropName.dav("getetag"),
        )
        private val DIR_PROPS = COMMON_PROPS + listOf(
            PropName.dav("quota-available-bytes"),
            PropName.dav("quota-used-bytes"),
        )

        fun humanSize(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val units = arrayOf("KB", "MB", "GB", "TB")
            var v = bytes / 1024.0
            var i = 0
            while (v >= 1024 && i < units.size - 1) {
                v /= 1024; i++
            }
            return String.format(Locale.US, if (v < 10) "%.1f %s" else "%.0f %s", v, units[i])
        }
    }
}
