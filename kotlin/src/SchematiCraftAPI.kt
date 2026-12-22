import java.io.*
import java.net.*
import java.nio.charset.StandardCharsets
import java.nio.file.*

/**
 * SchematiCraft In-Game API Client
 * 
 * A minimal, dependency-free Kotlin client for the SchematiCraft API.
 * Copy this file into your mod and customize as needed.
 * 
 * API Documentation: https://schematicraft.com/api/ingame/v1/docs
 * 
 * @param apiKey API key (must start with sk_live_ or sk_test_)
 * @param baseUrl Base URL for the API (default: https://schematicraft.com)
 * @param clientIdentifier Optional client identifier for telemetry. Format: name/version (platform)
 *                         Example: "my-mod/1.0.0 (fabric)"
 */
class SchematiCraftAPI(
    private val apiKey: String,
    baseUrl: String = "https://schematicraft.com",
    private val clientIdentifier: String? = null
) {
    private val baseUrl: String = "$baseUrl/api/ingame/v1"
    private val publicUrl: String = "$baseUrl/api/v1"

    companion object {
        /**
         * Version of this client library.
         *
         * The Java and Kotlin clients are released in lockstep: they expose the same
         * surface and carry the same version. If you change one, change both, and bump
         * this constant in both files. See the repository README for the release rule.
         */
        const val CLIENT_VERSION = "1.2.0"

        /** Read timeout for uploads. Large files with images are processed server side. */
        private const val UPLOAD_READ_TIMEOUT_MS = 180000
    }

    init {
        require(apiKey.startsWith("sk_")) { 
            "API key must start with sk_live_ or sk_test_" 
        }
    }
    
    // ========== Search ==========
    
    fun search(query: String, page: Int = 1, limit: Int = 20): String {
        val url = "$baseUrl/search?query=${URLEncoder.encode(query, "UTF-8")}&page=$page&limit=$limit"
        return get(url)
    }
    
    fun searchAI(query: String, page: Int = 1, limit: Int = 20): String {
        val json = """{"query":"${escapeJson(query)}","page":$page,"limit":$limit}"""
        return post("$baseUrl/search/ai", json)
    }
    
    // ========== Download ==========
    
    /** Downloads schematic in original format. */
    fun download(schematicId: String, outputFile: Path): DownloadResult {
        return download(schematicId, outputFile, null, null, null, null)
    }
    
    /**
     * Downloads with optional format conversion. Pass a stable requestId and reuse it
     * on every retry of the same logical download so quota is only consumed once.
     *
     * @param targetEditor Disambiguates formats shared by several tools, for example
     *                     "create" versus vanilla for .nbt. Omit to let the server pick.
     */
    fun download(
        schematicId: String,
        outputFile: Path,
        format: String? = null,
        targetEditor: String? = null,
        targetVersion: String? = null,
        requestId: String? = null
    ): DownloadResult {
        val params = mutableListOf<String>()
        format?.let { params.add("format=$it") }
        targetEditor?.let { params.add("targetEditor=${URLEncoder.encode(it, "UTF-8")}") }
        targetVersion?.let { params.add("targetVersion=$it") }
        params.add("force=true")
        
        val url = buildString {
            append("$baseUrl/schematics/$schematicId/download")
            if (params.isNotEmpty()) {
                append("?")
                append(params.joinToString("&"))
            }
        }
        
        val conn = openConnection(url)
        conn.requestMethod = "GET"
        requestId?.let { conn.setRequestProperty("X-Request-Id", it) }
        
        val status = conn.responseCode
        val responseRequestId = conn.getHeaderField("X-Request-Id")
        
        when (status) {
            409 -> {
                val retryAfter = parseRetryAfter(conn)
                throw AnalysisPendingException("Schematic analysis pending", retryAfter, responseRequestId)
            }
            402 -> throw QuotaExceededException("Download quota exhausted", readError(conn))
            429 -> {
                val retryAfter = parseRetryAfter(conn)
                throw RateLimitException("Rate limit exceeded", retryAfter)
            }
            in 400..599 -> throw APIException("Download failed: $status", readError(conn), status)
        }
        
        val downloadId = conn.getHeaderField("X-Download-Id")
        conn.inputStream.use { input ->
            Files.copy(input, outputFile, StandardCopyOption.REPLACE_EXISTING)
        }
        
        return DownloadResult(downloadId, outputFile, responseRequestId)
    }
    
    // ========== Public API: inspect and convert ==========

    /**
     * Reads a schematic file and returns its facts as JSON. Nothing is stored,
     * and it does not count toward the daily conversion allowance.
     */
    fun inspect(file: Path): String = readResponse(sendFile("$publicUrl/inspect", file))

    /**
     * Converts a schematic file to a format and tool, and writes the result to outputFile.
     * Only successful conversions count toward the account's daily allowance.
     * @param format target format, for example "schem" or "litematic"
     * @param tool target tool, for example "WorldEdit" or "Litematica"
     * @param version target Minecraft release, for example "1.20.1", or null for the tool's default
     */
    fun convert(file: Path, format: String, tool: String, version: String? = null, outputFile: Path): Path {
        val conn = sendFile("$publicUrl/convert", file, format, tool, version)
        if (conn.responseCode >= 400) readResponse(conn)
        conn.inputStream.use { Files.copy(it, outputFile, StandardCopyOption.REPLACE_EXISTING) }
        return outputFile
    }

    private fun sendFile(
        url: String,
        file: Path,
        format: String? = null,
        tool: String? = null,
        version: String? = null
    ): HttpURLConnection {
        val boundary = "----SchematiCraft" + System.currentTimeMillis()
        val conn = openConnection(url)
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        conn.doOutput = true
        conn.setChunkedStreamingMode(8192)
        conn.readTimeout = 180000
        conn.outputStream.use { out ->
            format?.let { writeField(out, boundary, "format", it) }
            tool?.let { writeField(out, boundary, "tool", it) }
            version?.let { writeField(out, boundary, "version", it) }
            writeFileStreaming(out, boundary, "file", file)
            out.write("--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
        }
        return conn
    }

    // ========== Upload ==========
    
    fun upload(
        file: Path,
        title: String? = null,
        minecraftVersion: String,
        loader: String
    ): String {
        return upload(file, title, null, minecraftVersion, loader, null, false, null, null)
    }

    /** Uploads schematic with streaming (no full file buffering). */
    fun upload(
        file: Path,
        title: String? = null,
        description: String? = null,
        minecraftVersion: String,
        loader: String,
        tags: String? = null
    ): String {
        return upload(file, title, description, minecraftVersion, loader, tags, false, null, null)
    }
    
    /**
     * Uploads schematic with full options.
     * @param isPublished If true, schematic is immediately public. Default is private.
     * @param bundleId Optional bundle ID to add the schematic to (must own the bundle).
     * @param images Optional list of image file paths (PNG/JPEG) to attach as screenshots.
     */
    fun upload(
        file: Path,
        title: String? = null,
        description: String? = null,
        minecraftVersion: String,
        loader: String,
        tags: String? = null,
        isPublished: Boolean = false,
        bundleId: String? = null,
        images: List<Path>? = null
    ): String {
        val boundary = "----SchematiCraft${System.currentTimeMillis()}"
        val conn = openConnection("$baseUrl/schematics")
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        conn.doOutput = true
        conn.setChunkedStreamingMode(8192) // Stream in 8KB chunks
        conn.readTimeout = UPLOAD_READ_TIMEOUT_MS

        try {
            conn.outputStream.use { out ->
                writeField(out, boundary, "minecraftVersion", minecraftVersion)
                writeField(out, boundary, "loader", loader)
                title?.let { writeField(out, boundary, "title", it) }
                description?.let { writeField(out, boundary, "description", it) }
                tags?.let { writeField(out, boundary, "tags", it) }
                if (isPublished) writeField(out, boundary, "isPublished", "true")
                bundleId?.let { writeField(out, boundary, "bundleId", it) }
                // Stream file directly without loading into memory
                writeFileStreaming(out, boundary, "file", file)
                images?.forEach { writeFileStreaming(out, boundary, "images", it) }
                out.write("--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8))
            }
        } catch (writeEx: IOException) {
            // Server rejected the request mid-stream. Read the actual error response,
            // otherwise a 413 surfaces as an unhelpful broken pipe.
            try {
                val status = conn.responseCode
                val body = readError(conn)
                throw APIException("Upload rejected (HTTP $status): $body", body, status)
            } catch (ae: APIException) {
                throw ae
            } catch (readEx: Exception) {
                throw IOException(
                    "${writeEx.message} (server response unreadable: ${readEx.message})",
                    writeEx
                )
            }
        }
        
        return readResponse(conn)
    }
    
    // ========== Feedback ==========
    
    /** Submit feedback for a download. outcome: "worked", "had_issues", "didnt_work" */
    fun submitFeedback(
        downloadId: String,
        outcome: String,
        issueCategory: String? = null,
        notes: String? = null
    ): String {
        return submitFeedback(downloadId, outcome, issueCategory, notes, null, null, null)
    }

    /**
     * Submit detailed feedback for a download.
     * @param outcome "worked", "had_issues", "didnt_work"
     * @param issueCategory Required if outcome != "worked". One of: "import_error_or_crash",
     *                      "missing_or_wrong_blocks", "wrong_orientation", "file_seems_corrupt", "other"
     * @param notes Free text notes about the issue
     * @param minecraftVersion e.g. "1.21.1"
     * @param modLoader e.g. "neoforge", "fabric", "forge"
     * @param modpack Optional modpack name
     */
    fun submitFeedback(
        downloadId: String,
        outcome: String,
        issueCategory: String? = null,
        notes: String? = null,
        minecraftVersion: String? = null,
        modLoader: String? = null,
        modpack: String? = null
    ): String {
        val json = buildString {
            append("""{"outcome":"${escapeJson(outcome)}"""")
            issueCategory?.let { append(""","issueCategory":"${escapeJson(it)}"""") }
            notes?.let { append(""","additionalNotes":"${escapeJson(it)}"""") }
            minecraftVersion?.let { append(""","minecraftVersion":"${escapeJson(it)}"""") }
            modLoader?.let { append(""","modLoader":"${escapeJson(it)}"""") }
            modpack?.let { append(""","modpack":"${escapeJson(it)}"""") }
            append("}")
        }
        return post("$baseUrl/downloads/$downloadId/feedback", json)
    }
    
    // ========== Status ==========
    
    fun getStatus(): String = get("$baseUrl/me/status")
    
    // ========== Library ==========
    
    /**
     * Get user's schematic library organized by bundles.
     * Returns JSON with: bundles (array with schematics) and unbundled (schematics not in any bundle).
     */
    fun getLibrary(): String = get("$baseUrl/me/library")

    // ========== Bundles ==========

    /**
     * Create a new bundle.
     * @param name Bundle name (required)
     * @param description Bundle description (optional)
     * @return JSON with: id, name, description
     */
    fun createBundle(name: String, description: String? = null): String {
        val json = buildString {
            append("""{"name":"${escapeJson(name)}"""")
            description?.let { append(""","description":"${escapeJson(it)}"""") }
            append("}")
        }
        return post("$baseUrl/bundles", json)
    }
    
    // ========== HTTP Helpers ==========
    
    private fun get(url: String): String {
        val conn = openConnection(url)
        conn.requestMethod = "GET"
        return readResponse(conn)
    }
    
    private fun post(url: String, json: String): String {
        val conn = openConnection(url)
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.doOutput = true
        conn.outputStream.use { out ->
            out.write(json.toByteArray(StandardCharsets.UTF_8))
        }
        return readResponse(conn)
    }
    
    private fun openConnection(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer $apiKey")
        conn.setRequestProperty("Accept", "application/json")
        clientIdentifier?.let { conn.setRequestProperty("X-Schematicraft-Client", it) }
        conn.connectTimeout = 30000
        conn.readTimeout = 60000
        return conn
    }
    
    private fun readResponse(conn: HttpURLConnection): String {
        val status = conn.responseCode
        
        when (status) {
            402 -> throw QuotaExceededException("Quota exhausted", readError(conn))
            429 -> {
                val retryAfter = parseRetryAfter(conn)
                val body = readError(conn)
                if (body.contains("QUOTA_EXCEEDED")) {
                    throw QuotaExceededException("Daily API conversion allowance used", body, 429)
                }
                throw RateLimitException("Rate limit exceeded", retryAfter)
            }
            in 400..599 -> throw APIException("HTTP $status", readError(conn), status)
        }
        
        return conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }
    
    private fun readError(conn: HttpURLConnection): String {
        return try {
            conn.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: "Unknown error"
        } catch (e: Exception) {
            "Unknown error"
        }
    }
    
    private fun parseRetryAfter(conn: HttpURLConnection): Int {
        val header = conn.getHeaderField("Retry-After")
        return header?.toIntOrNull() ?: 10
    }
    
    private fun writeField(out: OutputStream, boundary: String, name: String, value: String) {
        out.write("--$boundary\r\n".toByteArray(StandardCharsets.UTF_8))
        out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
        out.write("$value\r\n".toByteArray(StandardCharsets.UTF_8))
    }
    
    private fun writeFileStreaming(out: OutputStream, boundary: String, name: String, file: Path) {
        out.write("--$boundary\r\n".toByteArray(StandardCharsets.UTF_8))
        out.write("Content-Disposition: form-data; name=\"$name\"; filename=\"${file.fileName}\"\r\n".toByteArray(StandardCharsets.UTF_8))
        out.write("Content-Type: application/octet-stream\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
        Files.copy(file, out) // Streams directly, no buffering
        out.write("\r\n".toByteArray(StandardCharsets.UTF_8))
    }
    
    private fun escapeJson(s: String): String {
        return s.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
    }
    
    // ========== Result Types ==========
    
    data class DownloadResult(
        val downloadId: String?,
        val file: Path,
        val requestId: String?
    )
    
    // ========== Exceptions ==========
    
    open class APIException(
        message: String,
        val body: String?,
        val statusCode: Int
    ) : Exception(message)
    
    /** 429 - Rate limit exceeded. Retry after retryAfterSeconds. */
    class RateLimitException(
        message: String,
        val retryAfterSeconds: Int
    ) : APIException(message, null, 429)
    
    /** 402 - Quota exhausted, or 429 with QUOTA_EXCEEDED - daily API allowance used. Upgrade plan or wait for reset. */
    class QuotaExceededException(
        message: String,
        body: String?,
        statusCode: Int = 402
    ) : APIException(message, body, statusCode)
    
    /** 409 - Analysis pending. Retry download after delay. */
    class AnalysisPendingException(
        message: String,
        val retryAfterSeconds: Int,
        val requestId: String?
    ) : APIException(message, null, 409)
}

// ========== Example Usage ==========

fun main(args: Array<String>) {
    var apiKey = System.getenv("SCHEMATICRAFT_API_KEY")
    if (apiKey == null && args.isNotEmpty()) apiKey = args[0]
    if (apiKey == null) {
        System.err.println("Usage: kotlin SchematiCraftAPIKt <api_key>")
        System.err.println("Or set SCHEMATICRAFT_API_KEY environment variable")
        System.exit(1)
    }
    
    val baseUrl = System.getenv("SCHEMATICRAFT_API_URL")
    val api = if (baseUrl != null) {
        SchematiCraftAPI(apiKey, baseUrl)
    } else {
        SchematiCraftAPI(apiKey)
    }
    
    println("=== SchematiCraft API Example ===\n")
    
    // 1. Check status
    println("1. Checking API status...")
    val status = api.getStatus()
    println("   ${status.take(200)}...\n")
    
    // 2. Search for schematics
    println("2. Searching for 'castle'...")
    val results = api.search("castle", 1, 5)
    println("   ${results.take(300)}...\n")
    
    // 3. Get library (bundles + unbundled schematics)
    println("3. Getting schematic library...")
    val library = api.getLibrary()
    println("   ${library.take(300)}...\n")
    
    println("Done!")
}
