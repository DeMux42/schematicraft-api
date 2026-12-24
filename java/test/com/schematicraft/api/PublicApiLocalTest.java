package com.schematicraft.api;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Offline check of inspect and convert against a local server. No key or network needed.
 *   javac -d test/out src/com/schematicraft/api/SchematiCraftAPI.java test/com/schematicraft/api/PublicApiLocalTest.java
 *   java -cp test/out com.schematicraft.api.PublicApiLocalTest
 */
public class PublicApiLocalTest {
    public static void main(String[] args) throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/inspect", ex -> {
            seen.set(ex.getRequestURI() + "\n" + ex.getRequestHeaders().getFirst("Authorization") + "\n" + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = "{\"format\":\"schem\",\"blocks\":1}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.createContext("/api/v1/convert", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
            seen.set(body);
            if (body.contains("QUOTA_ME")) {
                byte[] out = "{\"code\":\"QUOTA_EXCEEDED\",\"message\":\"used\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Retry-After", "3600");
                ex.sendResponseHeaders(429, out.length);
                ex.getResponseBody().write(out);
            } else {
                byte[] out = new byte[] { 1, 2, 3, 4, (byte) 0xFF };
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
            }
            ex.close();
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        SchematiCraftAPI api = new SchematiCraftAPI("sk_test_local", base);
        Path in = Files.createTempFile("castle", ".litematic");
        Files.write(in, "FILEBYTES".getBytes(StandardCharsets.UTF_8));
        int fails = 0;

        String facts = api.inspect(in);
        String req = seen.get();
        fails += check("inspect returns the JSON", facts.contains("\"blocks\":1"));
        fails += check("inspect posts to /api/v1/inspect with the key", req.startsWith("/api/v1/inspect\nBearer sk_test_local"));
        fails += check("inspect sends the file and no target fields", req.contains("name=\"file\"") && req.contains("FILEBYTES") && !req.contains("name=\"format\""));

        Path out = Files.createTempFile("castle", ".schem");
        api.convert(in, "schem", "WorldEdit", "1.20.1", out);
        String body = seen.get();
        fails += check("convert sends format, tool, version and file", body.contains("name=\"format\"\r\n\r\nschem") && body.contains("name=\"tool\"\r\n\r\nWorldEdit") && body.contains("name=\"version\"\r\n\r\n1.20.1") && body.contains("FILEBYTES"));
        byte[] got = Files.readAllBytes(out);
        fails += check("convert writes the exact response bytes", got.length == 5 && got[4] == (byte) 0xFF);

        Path quota = Files.createTempFile("quota", ".schem");
        Files.write(quota, "QUOTA_ME".getBytes(StandardCharsets.UTF_8));
        try {
            api.convert(quota, "schem", "WorldEdit", null, out);
            fails += check("a used allowance throws", false);
        } catch (SchematiCraftAPI.QuotaExceededException e) {
            fails += check("a used allowance throws QuotaExceededException with 429", e.statusCode == 429 && e.body.contains("QUOTA_EXCEEDED"));
        }
        fails += check("convert omits version when null", !seen.get().contains("name=\"version\""));

        server.stop(0);
        System.out.println(fails == 0 ? "ALL PASS" : fails + " FAILED");
        System.exit(fails == 0 ? 0 : 1);
    }

    static int check(String name, boolean ok) {
        System.out.println((ok ? "pass " : "FAIL ") + name);
        return ok ? 0 : 1;
    }
}
