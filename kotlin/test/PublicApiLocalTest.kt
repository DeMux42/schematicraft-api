/**
 * Offline check of inspect and convert against a local server. No key or network needed.
 *   kotlinc src/SchematiCraftAPI.kt test/PublicApiLocalTest.kt -include-runtime -d out.jar
 *   java -cp out.jar PublicApiLocalTestKt
 */
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

fun main() {
    val seen = AtomicReference<String>()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/api/v1/inspect") { ex ->
        seen.set(ex.requestURI.toString() + "\n" + ex.requestHeaders.getFirst("Authorization") + "\n" + String(ex.requestBody.readAllBytes(), StandardCharsets.UTF_8))
        val out = "{\"blocks\":1}".toByteArray()
        ex.sendResponseHeaders(200, out.size.toLong()); ex.responseBody.write(out); ex.close()
    }
    server.createContext("/api/v1/convert") { ex ->
        val body = String(ex.requestBody.readAllBytes(), StandardCharsets.ISO_8859_1)
        seen.set(body)
        if (body.contains("QUOTA_ME")) {
            val out = "{\"code\":\"QUOTA_EXCEEDED\"}".toByteArray()
            ex.sendResponseHeaders(429, out.size.toLong()); ex.responseBody.write(out)
        } else {
            val out = byteArrayOf(1, 2, 3, 4, 0xFF.toByte())
            ex.sendResponseHeaders(200, out.size.toLong()); ex.responseBody.write(out)
        }
        ex.close()
    }
    server.start()
    val api = SchematiCraftAPI("sk_test_local", "http://127.0.0.1:${server.address.port}")
    val input = Files.createTempFile("castle", ".litematic"); Files.write(input, "FILEBYTES".toByteArray())
    var fails = 0
    fun check(name: String, ok: Boolean) { println((if (ok) "pass " else "FAIL ") + name); if (!ok) fails++ }

    check("inspect returns the JSON", api.inspect(input).contains("\"blocks\":1"))
    check("inspect posts to /api/v1/inspect with the key", seen.get().startsWith("/api/v1/inspect\nBearer sk_test_local"))
    check("inspect sends no target fields", seen.get().contains("FILEBYTES") && !seen.get().contains("name=\"format\""))
    val out = Files.createTempFile("castle", ".schem")
    api.convert(input, "schem", "WorldEdit", "1.20.1", out)
    val b = seen.get()
    check("convert sends format, tool, version and file", b.contains("name=\"format\"\r\n\r\nschem") && b.contains("name=\"tool\"\r\n\r\nWorldEdit") && b.contains("name=\"version\"\r\n\r\n1.20.1") && b.contains("FILEBYTES"))
    val got = Files.readAllBytes(out)
    check("convert writes the exact response bytes", got.size == 5 && got[4] == 0xFF.toByte())
    val q = Files.createTempFile("quota", ".schem"); Files.write(q, "QUOTA_ME".toByteArray())
    try {
        api.convert(q, "schem", "WorldEdit", outputFile = out); check("a used allowance throws", false)
    } catch (e: SchematiCraftAPI.QuotaExceededException) {
        check("a used allowance throws QuotaExceededException with 429", e.statusCode == 429)
    }
    check("convert omits version when null", !seen.get().contains("name=\"version\""))
    server.stop(0)
    println(if (fails == 0) "ALL PASS" else "$fails FAILED")
    exitProcess(if (fails == 0) 0 else 1)
}
