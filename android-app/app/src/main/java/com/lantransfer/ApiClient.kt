package com.lantransfer

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 局域网互传 API 客户端（HTTPS + TOFU 证书指纹固定）。
 *
 * 安全策略：
 *  1. 只允许 HTTPS，口令随每次请求携带，服务端校验。
 *  2. TOFU 指纹固定：首次连接记录服务器证书 SHA-256 指纹，
 *     之后指纹变化（中间人攻击或电脑端证书重建）立即拒绝连接，
 *     用户可在界面上确认后清除旧指纹重连。
 */
data class SpaceInfo(val name: String, val mode: String, val description: String)

/** 服务端目录浏览返回的一个子目录（只读，只有名字与是否可写）。 */
data class DirEntry(val name: String, val writable: Boolean)

/** 服务端目录浏览结果：当前路径、父级、当前目录是否可写、子目录列表。 */
data class DirListing(
    val path: String,
    val parent: String,
    val writable: Boolean,
    val truncated: Boolean,
    val roots: List<String>,
    val dirs: List<DirEntry>
)

class ApiClient(baseUrl: String, private val token: String, context: Context) {

    companion object {
        private const val TAG = "ApiClient"
        const val ERR_CERT_CHANGED = "CERT_CHANGED"
    }

    /** 保留用户填写的协议；未写协议时默认 https。支持服务端 --no-tls 的明文 HTTP 模式 */
    private val baseUrl: String = baseUrl.trim().removeSuffix("/").let {
        when {
            it.startsWith("https://", ignoreCase = true) -> it
            it.startsWith("http://", ignoreCase = true) -> it
            else -> "https://$it"
        }
    }

    private val pins = context.applicationContext
        .getSharedPreferences("lantransfer_pins", Context.MODE_PRIVATE)
    private val hostKey: String = URL(baseUrl).let { "${it.host}:${it.port}" }

    /** 最近一次失败的错误信息（供界面展示），null 表示无错误 */
    var lastError: String? = null

    /** 最近一次失败是否由证书指纹变化引起 */
    var pinMismatch: Boolean = false
        private set

    // ------------------------------------------------------------------
    // TrustManager：TOFU 证书指纹固定
    // ------------------------------------------------------------------
    private inner class PinnedTrustManager : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull()
                ?: throw CertificateException("服务器未提供证书")
            val fp = sha256(leaf.encoded)
            val saved = pins.getString(hostKey, null)
            when {
                saved == null -> {
                    pins.edit().putString(hostKey, fp).apply()
                    Log.i(TAG, "已固定 $hostKey 证书指纹: $fp")
                }
                !saved.equals(fp, ignoreCase = true) -> {
                    pinMismatch = true
                    throw CertificateException(ERR_CERT_CHANGED)
                }
            }
        }
    }

    private fun sha256(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString(":") { "%02X".format(it) }
    }

    /** 清除本机的证书指纹记录（电脑端证书重建后使用） */
    fun resetPin() {
        pins.edit().remove(hostKey).apply()
        pinMismatch = false
    }

    private val sslContext: SSLContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(PinnedTrustManager()), SecureRandom())
    }

    // ------------------------------------------------------------------
    // 连接工厂
    // ------------------------------------------------------------------
    /** 打开连接；HTTPS 时应用指纹固定。主机名校验由指纹固定替代（证书无 IP SAN）。 */
    fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = sslContext.socketFactory
            conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
        }
        return conn
    }

    private fun buildUrl(path: String, extraQuery: String? = null): String {
        val sep = if (baseUrl.endsWith("/")) "" else "/"
        var url = "${baseUrl}${sep}${path}?k=$token"
        if (!extraQuery.isNullOrBlank()) url += "&$extraQuery"
        return url
    }

    // ------------------------------------------------------------------
    // 业务 API
    // ------------------------------------------------------------------
    fun listFiles(space: String? = null): List<FileItem> {
        val extra = if (space.isNullOrBlank()) null
        else "space=" + URLEncoder.encode(space, "UTF-8")
        val conn = open(buildUrl("api/files", extra))
        conn.requestMethod = "GET"
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("Cache-Control", "no-store")
        lastError = null

        try {
            if (conn.responseCode != 200) {
                lastError = httpError(conn.responseCode)
                return emptyList()
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val arr = json.optJSONArray("files") ?: return emptyList()
            val result = mutableListOf<FileItem>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(FileItem(
                    name = o.getString("name"),
                    size = o.getLong("size"),
                    mtime = o.getLong("mtime"),
                    kind = o.getString("kind"),
                    space = o.optString("space", "")
                ))
            }
            return result
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "listFiles failed", e)
            return emptyList()
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 浏览电脑上的目录（只读，只列子目录）。path 为空时由服务端返回用户主目录。
     * 越界 / 不存在等错误会把服务端中文原因放进 lastError。
     */
    fun listDirs(path: String? = null): DirListing? {
        lastError = null
        pinMismatch = false
        val extra = if (path.isNullOrBlank()) null
        else "path=" + URLEncoder.encode(path, "UTF-8")
        val conn = open(buildUrl("api/fs/dirs", extra))
        conn.requestMethod = "GET"
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        try {
            if (conn.responseCode != 200) {
                lastError = serverError(conn)
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val arr = json.optJSONArray("dirs") ?: return null
            val dirs = mutableListOf<DirEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                dirs.add(DirEntry(o.optString("name", ""), o.optBoolean("writable", false)))
            }
            val rootsArray = json.optJSONArray("roots")
            val roots = mutableListOf<String>()
            if (rootsArray != null) {
                for (i in 0 until rootsArray.length()) roots.add(rootsArray.getString(i))
            }
            return DirListing(
                path = json.optString("path", ""),
                parent = json.optString("parent", ""),
                writable = json.optBoolean("writable", false),
                truncated = json.optBoolean("truncated", false),
                roots = roots,
                dirs = dirs
            )
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "listDirs failed", e)
            return null
        } finally {
            conn.disconnect()
        }
    }

    /** 新建分区（需要全局口令）；失败时 lastError 为服务端返回的中文原因。 */
    fun createSpace(name: String, path: String, mode: String, description: String): Boolean {
        lastError = null
        pinMismatch = false
        val body = JSONObject()
            .put("name", name.trim())
            .put("path", path.trim())
            .put("mode", mode)
            .put("description", description.trim())
            .toString()
        val conn = open(buildUrl("api/spaces"))
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) {
                lastError = serverError(conn)
                return false
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(text).optBoolean("ok", false)
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "createSpace failed", e)
            return false
        } finally {
            conn.disconnect()
        }
    }

    /** 拉取空间列表（名称 / 读写模式 / 说明）。 */
    fun listSpaces(): List<SpaceInfo> {
        val conn = open(buildUrl("api/spaces"))
        conn.requestMethod = "GET"
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        lastError = null
        return try {
            if (conn.responseCode != 200) {
                lastError = httpError(conn.responseCode)
                return emptyList()
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONObject(body).optJSONArray("spaces") ?: return emptyList()
            val result = mutableListOf<SpaceInfo>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(SpaceInfo(
                    name = o.optString("name", ""),
                    mode = o.optString("mode", "rw"),
                    description = o.optString("description", "")
                ))
            }
            result
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "listSpaces failed", e)
            emptyList()
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 上传文件，onProgress(sentBytes, totalBytes) 会随上传进度回调。
     * space 为空时使用服务端默认空间（保持旧行为）。
     */
    fun uploadFile(
        name: String,
        inputStream: InputStream,
        size: Long,
        space: String? = null,
        subdir: String? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Boolean {
        lastError = null
        pinMismatch = false
        if (size <= 0) {
            lastError = "无法读取文件大小，请换一个文件重试"
            return false
        }
        val encoded = URLEncoder.encode(name, "UTF-8")
        val query = "name=$encoded" +
            (if (space.isNullOrBlank()) "" else "&space=" + URLEncoder.encode(space, "UTF-8")) +
            (if (subdir.isNullOrBlank()) "" else "&subdir=" + URLEncoder.encode(subdir, "UTF-8"))
        val conn = open(buildUrl("api/upload", query))
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        conn.setRequestProperty("Content-Length", size.toString())

        try {
            inputStream.use { stream ->
                conn.outputStream.use { os ->
                    val buf = ByteArray(65536)
                    var sent = 0L
                    onProgress(0L, size)
                    while (sent < size) {
                        val read = stream.read(buf, 0, minOf(buf.size.toLong(), size - sent).toInt())
                        if (read <= 0) break
                        os.write(buf, 0, read)
                        sent += read
                        onProgress(sent, size)
                    }
                    if (sent < size) {
                        lastError = "文件读取中断（已发送 $sent / $size 字节）"
                        return false
                    }
                }
            }
            if (conn.responseCode != 200) {
                lastError = httpError(conn.responseCode)
                return false
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(body).optBoolean("ok", false)
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "upload failed", e)
            return false
        } finally {
            conn.disconnect()
        }
    }

    // ==================================================================
    // 大文件分片上传（session create → PUT chunk → commit）
    // 智能上传 uploadFileSmart：> LARGE_FILE_THRESHOLD 自动走分片，否则走单 POST
    // ==================================================================

    /** 超过这个阈值走分片上传（20MB），避免单次 POST 长时间占用连接 */
    val LARGE_FILE_THRESHOLD = 20L * 1024 * 1024

    /** 客户端默认分片大小：服务端 SESSION_CHUNK_SIZE = 8MB，我们保守用 6MB 避免 HTTP 包过大 */
    private val CLIENT_CHUNK_SIZE = 6L * 1024 * 1024

    data class UploadSession(
        val uploadId: String,
        val offset: Long,
        val chunkSize: Long,
        val totalSize: Long,
        val space: String,
        val name: String
    )

    /**
     * 智能上传：小文件走单 POST /api/upload；大文件自动走分片会话。
     * 分片上传支持中间网络中断后的续传（从服务端 offset 继续）。
     * 整体回调 onProgress(sentBytesOfThisCall, totalBytes)，分片内自动累计。
     */
    fun uploadFileSmart(
        name: String,
        inputStream: InputStream,
        size: Long,
        space: String? = null,
        subdir: String? = null,
        expectedSha256: String? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Boolean {
        lastError = null
        pinMismatch = false
        if (size <= 0) {
            lastError = "无法读取文件大小，请换一个文件重试"
            return false
        }

        // 小文件直接走单 POST（路径最短、无状态）
        if (size < LARGE_FILE_THRESHOLD && expectedSha256 == null) {
            return uploadFile(name, inputStream, size, space, subdir, onProgress)
        }

        // 大文件：创建会话 → 分片 PUT → commit（中间断了可以从 offset 续传）
        val spaceName = space?.takeIf { it.isNotEmpty() }
        val encoded = URLEncoder.encode(name, "UTF-8")
        val createQuery = "name=$encoded&size=$size" +
            (if (spaceName != null) "&space=" + URLEncoder.encode(spaceName, "UTF-8") else "") +
            (if (!expectedSha256.isNullOrBlank()) "&sha256=$expectedSha256" else "") +
            (if (!subdir.isNullOrBlank()) "&subdir=" + URLEncoder.encode(subdir, "UTF-8") else "")

        val createConn = open(buildUrl("api/upload/session", createQuery))
        createConn.requestMethod = "POST"
        createConn.connectTimeout = 15000
        createConn.readTimeout = 15000
        createConn.setRequestProperty("Content-Length", "0")
        createConn.doOutput = true

        val session: UploadSession = try {
            createConn.outputStream.close() // POST 0 字节触发请求
            if (createConn.responseCode != 200) {
                lastError = serverError(createConn)
                return false
            }
            val body = createConn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            UploadSession(
                uploadId = json.optString("upload_id", ""),
                offset = json.optLong("offset", 0),
                chunkSize = json.optLong("chunk_size", CLIENT_CHUNK_SIZE),
                totalSize = json.optLong("size", size),
                space = json.optString("space", spaceName.orEmpty()),
                name = json.optString("name", name)
            )
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "uploadFileSmart create failed", e)
            return false
        } finally {
            createConn.disconnect()
        }

        if (session.uploadId.isEmpty()) {
            lastError = "创建上传会话失败（未返回 upload_id）"
            return false
        }

        // 读取分片并 PUT；支持中途失败后续传
        var offset = session.offset
        val buf = ByteArray(minOf(session.chunkSize, CLIENT_CHUNK_SIZE).toInt())
        var sentTotal = 0L
        onProgress(0L, size)

        while (offset < session.totalSize) {
            val chunkLen = minOf(buf.size.toLong(), session.totalSize - offset).toInt()
            val read = inputStream.read(buf, 0, chunkLen)
            if (read <= 0) {
                lastError = "文件读取中断（期望至少再传 ${session.totalSize - offset} 字节）"
                abortSession(session.uploadId)
                return false
            }
            val chunk = buf.copyOf(read)

            if (!uploadSessionChunk(session.uploadId, offset, chunk)) {
                // 分片写入失败——查一下服务端实际 offset，能续就续
                val status = getSessionStatus(session.uploadId)
                if (status != null && status.offset > offset) {
                    offset = status.offset
                    Log.i(TAG, "resume from offset $offset after chunk failure")
                    continue
                }
                abortSession(session.uploadId)
                return false
            }

            offset += read
            sentTotal += read
            onProgress(sentTotal, size)
        }

        // commit（如果创建时带了 sha256，服务端会校验）
        val ok = commitSession(session.uploadId, expectedSha256)
        if (!ok) abortSession(session.uploadId)
        return ok
    }

    /** PUT 单块分片；返回 true 表示服务端已确认写入。 */
    private fun uploadSessionChunk(uploadId: String, offset: Long, data: ByteArray): Boolean {
        lastError = null
        val query = "offset=$offset"
        val conn = open(buildUrl("api/upload/session/$uploadId", query))
        conn.requestMethod = "PUT"
        conn.doOutput = true
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        conn.setRequestProperty("Content-Length", data.size.toString())
        return try {
            conn.outputStream.use { it.write(data) }
            val code = conn.responseCode
            if (code != 200) {
                lastError = serverError(conn)
                false
            } else {
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    .optBoolean("ok", false)
            }
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "uploadSessionChunk failed at offset=$offset", e)
            false
        } finally {
            conn.disconnect()
        }
    }

    /** 查会话状态（已上传到哪个 offset），用于续传时对齐 */
    private fun getSessionStatus(uploadId: String): UploadSession? {
        lastError = null
        val conn = open(buildUrl("api/upload/session/$uploadId"))
        conn.requestMethod = "GET"
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        return try {
            if (conn.responseCode != 200) return null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            UploadSession(
                uploadId = json.optString("upload_id", uploadId),
                offset = json.optLong("offset", 0),
                chunkSize = json.optLong("chunk_size", CLIENT_CHUNK_SIZE),
                totalSize = json.optLong("size", 0),
                space = json.optString("space", ""),
                name = json.optString("name", "")
            )
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** commit：服务端合并分片 +（可选）sha256 校验。 */
    private fun commitSession(uploadId: String, expectedSha256: String?): Boolean {
        lastError = null
        val extra = if (!expectedSha256.isNullOrBlank()) "&sha256=$expectedSha256" else ""
        val conn = open(buildUrl("api/upload/session/$uploadId/commit", extra))
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Length", "0")
        return try {
            conn.outputStream.close()
            val code = conn.responseCode
            if (code != 200) {
                lastError = serverError(conn)
                false
            } else {
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    .optBoolean("ok", false)
            }
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "commitSession failed", e)
            false
        } finally {
            conn.disconnect()
        }
    }

    /** 放弃分片会话（清理服务端临时文件） */
    private fun abortSession(uploadId: String) {
        runCatching {
            val conn = open(buildUrl("api/upload/session/$uploadId"))
            conn.requestMethod = "DELETE"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.responseCode
            conn.disconnect()
        }
    }

    /** 计算文件 SHA-256（只用于可选的服务端校验，普通上传不必算） */
    fun computeSha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 下载文件到 dest，onProgress(downloadedBytes, totalBytes) 随进度回调。
     * 使用 dest.part 作为临时文件：失败时保留，重试时用 Range 从断点继续。
     */
    fun downloadFile(
        name: String,
        dest: File,
        space: String? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Boolean {
        lastError = null
        pinMismatch = false
        val encoded = URLEncoder.encode(name, "UTF-8")
        val part = File(dest.parentFile, dest.name + ".part")
        var offset = if (part.exists()) part.length() else 0L
        val query = "name=$encoded" + if (space.isNullOrBlank()) ""
        else "&space=" + URLEncoder.encode(space, "UTF-8")
        val conn = open(buildUrl("download", query))
        conn.requestMethod = "GET"
        conn.connectTimeout = 15000
        conn.readTimeout = 60000
        if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")

        return try {
            val code = conn.responseCode
            if (code != 200 && code != 206) {
                lastError = httpError(code)
                return false
            }
            if (offset > 0 && code == 200) {
                // 服务端没接受 Range（文件已变化），从头下载
                part.delete()
                offset = 0L
            }
            var total = -1L
            if (code == 206) {
                val header = conn.getHeaderField("Content-Range") ?: ""
                val start = header.substringAfter("bytes ", "")
                    .substringBefore("-").toLongOrNull()
                val remoteTotal = header.substringAfter("/", "").toLongOrNull()
                if (start == null || start != offset) {
                    part.delete()
                    lastError = "断点与服务器文件不匹配，已重新开始，请重试"
                    return false
                }
                total = remoteTotal ?: -1L
            } else {
                total = conn.contentLengthLong.takeIf { it > 0 }?.plus(offset) ?: -1L
            }

            var done = offset
            conn.inputStream.use { input ->
                FileOutputStream(part, offset > 0).use { os ->
                    val buf = ByteArray(65536)
                    onProgress(done, total)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        os.write(buf, 0, read)
                        done += read
                        onProgress(done, total)
                    }
                }
            }
            if (total > 0 && done < total) {
                lastError = "下载中断（已保留 ${FileItem.formatSize(done)} / " +
                    "${FileItem.formatSize(total)}），点重试可继续"
                false
            } else {
                if (dest.exists()) dest.delete()
                if (part.renameTo(dest)) {
                    true
                } else {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                    true
                }
            }
        } catch (e: Exception) {
            // 保留 part 文件，下一次点击重试时从断点继续
            lastError = errorText(e) + "（已保留下载断点，可重试续传）"
            Log.e(TAG, "download failed", e)
            false
        } finally {
            conn.disconnect()
        }
    }

    fun deleteFile(name: String, space: String? = null): Boolean {
        val encoded = URLEncoder.encode(name, "UTF-8")
        val query = "name=$encoded" + if (space.isNullOrBlank()) ""
        else "&space=" + URLEncoder.encode(space, "UTF-8")
        val conn = open(buildUrl("api/files", query))
        conn.requestMethod = "DELETE"
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        lastError = null

        try {
            if (conn.responseCode != 200) {
                lastError = httpError(conn.responseCode)
                return false
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(body).optBoolean("ok", false)
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "delete failed", e)
            return false
        } finally {
            conn.disconnect()
        }
    }

    fun testConnection(): Boolean {
        lastError = null
        pinMismatch = false
        return try {
            val conn = open(buildUrl("api/info"))
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            val code = conn.responseCode
            if (code != 200) lastError = httpError(code)
            conn.disconnect()
            code == 200
        } catch (e: Exception) {
            lastError = errorText(e)
            Log.e(TAG, "testConnection failed", e)
            false
        }
    }

    // ------------------------------------------------------------------
    // 错误翻译
    // ------------------------------------------------------------------
    /** 优先取服务端返回的中文 error 原文，取不到才退回通用文案。 */
    private fun serverError(conn: HttpURLConnection): String {
        val raw = try {
            (conn.errorStream ?: conn.inputStream)?.bufferedReader()?.use { it.readText() }
        } catch (_: Exception) {
            null
        }
        val message = raw?.let {
            try {
                JSONObject(it).optString("error", "")
            } catch (_: Exception) {
                ""
            }
        }.orEmpty()
        return message.ifBlank { httpError(conn.responseCode) }
    }

    private fun httpError(code: Int): String = when (code) {
        401, 403 -> "口令错误或已失效，请重新扫描电脑端二维码"
        404 -> "服务器上找不到这个文件"
        in 500..599 -> "电脑端处理失败（HTTP $code），请稍后重试"
        else -> "服务器返回 HTTP $code"
    }

    fun errorText(e: Throwable): String {
        val msg = (e.message ?: "") + " " + (e.cause?.message ?: "")
        return when {
            msg.contains(ERR_CERT_CHANGED) ->
                "电脑端的证书指纹变了（可能重装过程序）。确认是你自己的电脑后，点“清除并重连”。"
            msg.contains("CLEARTEXT") || msg.contains("cleartext") ->
                "系统拦截了明文连接。请安装最新版 App（已放开局域网明文），或让电脑端以 HTTPS 启动后重试。"
            msg.contains("certificate") || msg.contains("handshake") || msg.contains("SSL") ->
                "HTTPS 握手失败：若电脑端是以 --no-tls 明文启动的，请把地址改成 http:// 开头再连。"
            msg.contains("ConnectException") || msg.contains("SocketTimeout") ||
                msg.contains("timeout") || msg.contains("Failed to connect") ->
                "连不上，请确认手机和电脑在同一个 Wi-Fi，且电脑端程序已启动、防火墙允许访问。"
            msg.contains("UnknownHost") -> "地址格式错误，应形如 https://192.168.1.10:8765"
            else -> msg.trim().ifBlank { e.javaClass.simpleName }
        }
    }
}
