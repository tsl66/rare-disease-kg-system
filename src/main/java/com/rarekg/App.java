package com.rarekg;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** 系统入口：加载自包含 HPO-like 知识图谱，启动 Java REST 后端 + 静态前端服务。
 *  零第三方依赖，JDK 12+ 直接编译运行。 */
public final class App {
    private static Path baseDir;

    public static void main(String[] args) throws Exception {
        baseDir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        if (!Files.exists(baseDir.resolve("data")) && args.length > 0) {
            baseDir = Paths.get(args[0]).toAbsolutePath();
        }
        Path kgPath = baseDir.resolve("data/kg.json");
        if (!Files.exists(kgPath)) throw new FileNotFoundException("找不到知识图谱数据: " + kgPath);
        Kg kg = Kg.load(kgPath);
        ApiHandler api = new ApiHandler(kg);

        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        String host = System.getenv().getOrDefault("HOST", "127.0.0.1");
        HttpServer server = HttpServer.create(new InetSocketAddress(host, port), 0);
        server.createContext("/api", api::handle);
        server.createContext("/", App::staticFile);
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4));
        server.start();
        System.out.println("============================================================");
        System.out.println(" 罕见病知识图谱多跳混合推理系统 · Java 后端已启动");
        System.out.println(" 地址: http://" + host + ":" + port + "/");
        System.out.println(" KG: " + kg.nodes.size() + " 节点 / "
                + kg.tasks.values().stream().mapToInt(List::size).sum() + " 任务");
        System.out.println(" API: /api/health  /api/reason  /api/experiments/*");
        System.out.println("============================================================");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { server.stop(0); System.out.println("已停止"); }));
    }

    private static void staticFile(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath();
        if ("OPTIONS".equalsIgnoreCase(x.getRequestMethod())) {
            x.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            x.sendResponseHeaders(204, -1); x.close(); return;
        }
        if ("/".equals(path)) path = "/index.html";
        Path file = baseDir.resolve("web").resolve(path.substring(1)).normalize();
        Path webRoot = baseDir.resolve("web").normalize();
        if (!file.startsWith(webRoot) || !Files.isRegularFile(file)) {
            byte[] msg = "404 Not Found".getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(404, msg.length);
            try (OutputStream os = x.getResponseBody()) { os.write(msg); }
            return;
        }
        String name = file.getFileName().toString();
        String mime = name.endsWith(".html") ? "text/html; charset=utf-8"
                : name.endsWith(".js") ? "application/javascript; charset=utf-8"
                : name.endsWith(".css") ? "text/css; charset=utf-8"
                : name.endsWith(".json") ? "application/json; charset=utf-8"
                : name.endsWith(".svg") ? "image/svg+xml"
                : name.endsWith(".png") ? "image/png"
                : "application/octet-stream";
        byte[] bytes = Files.readAllBytes(file);
        x.getResponseHeaders().set("Content-Type", mime);
        x.getResponseHeaders().set("Cache-Control", "no-cache");
        x.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = x.getResponseBody()) { os.write(bytes); }
    }
}
