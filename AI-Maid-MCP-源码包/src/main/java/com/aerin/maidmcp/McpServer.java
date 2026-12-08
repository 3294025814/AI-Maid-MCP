package com.aerin.maidmcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 最小 MCP Streamable HTTP 服务：只实现 initialize / ping / tools/list / tools/call。
 * 只监听 127.0.0.1，只接受 POST /mcp。
 */
public class McpServer {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().create();

    public static final int PORT = 18081;

    private final MinecraftServer minecraftServer;
    private HttpServer http;
    private ExecutorService executor;

    public McpServer(MinecraftServer minecraftServer) {
        this.minecraftServer = minecraftServer;
    }

    public void start() throws IOException {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
        executor = Executors.newCachedThreadPool();
        http.setExecutor(executor);
        http.createContext("/mcp", this::handle);
        http.start();
    }

    public void stop() {
        if (http != null) {
            http.stop(0);
            http = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        JsonElement id = null;
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
                send(exchange, 405, error(null, -32600, "Only POST /mcp is supported"));
                return;
            }

            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject request = JsonParser.parseString(body).getAsJsonObject();
            id = request.get("id");
            String method = request.has("method") ? request.get("method").getAsString() : "";
            // MCP 通知没有 id，按规范返回 202，不要回 JSON-RPC error。
            if (id == null || method.startsWith("notifications/")) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            JsonObject params = request.has("params") && request.get("params").isJsonObject()
                    ? request.getAsJsonObject("params") : new JsonObject();

            JsonObject result;
            switch (method) {
                case "initialize":
                    result = initialize();
                    break;
                case "ping":
                    result = new JsonObject();
                    break;
                case "tools/list":
                    result = McpTools.list();
                    break;
                case "tools/call":
                    result = callTool(params);
                    break;
                default:
                    send(exchange, 200, error(id, -32601, "Method not found: " + method));
                    return;
            }

            JsonObject response = new JsonObject();
            response.addProperty("jsonrpc", "2.0");
            if (id != null) response.add("id", id);
            response.add("result", result);
            send(exchange, 200, response);
        } catch (Exception e) {
            LOGGER.warn("[maidmcp] request failed", e);
            send(exchange, 200, error(id, -32603, "Internal error: " + e.getMessage()));
        }
    }

    private JsonObject initialize() {
        JsonObject capabilities = new JsonObject();
        capabilities.add("tools", new JsonObject());

        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", "maidmcp");
        serverInfo.addProperty("version", "0.1.0");

        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", "2025-06-18");
        result.add("capabilities", capabilities);
        result.add("serverInfo", serverInfo);
        result.addProperty("instructions",
                "Minecraft 女仆 MCP。提供状态查询、地面分析、清地、填方、一键整平、建房（服务器快速/女仆逐块，女仆会沿房子分段走动）、生存木屋/简陋庇护所（按箱子/背包材料自适应，tier=auto/hut/wood，autoLevel=true 建房前自动削平/补平）、砍树（可清叶补种、存箱）、矿道（可存箱）、箱子物流（玩家/女仆背包存入附近箱子）、最小合成（craft_item：原木→木板→木棍→工作台/门/木工具）、树木/矿物扫描、选址、多任务队列（queue_task，支持多项和退出后继续）、任务控制和女仆本体指令（跟随/停留/坐下/守卫）。女仆血量低于 4 颗心会自动暂停并传回主人身边，回到 6 颗心自动继续。修改类任务会跳过玩家与女仆脚下 3×3。");
        return result;
    }

    private JsonObject callTool(JsonObject params) {
        String name = params.has("name") ? params.get("name").getAsString() : "";
        JsonObject arguments = params.has("arguments") && params.get("arguments").isJsonObject()
                ? params.getAsJsonObject("arguments") : new JsonObject();

        JsonObject result = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject text = new JsonObject();
        text.addProperty("type", "text");
        try {
            text.addProperty("text", McpTools.call(name, arguments, minecraftServer));
            result.addProperty("isError", false);
        } catch (McpTools.ToolException e) {
            text.addProperty("text", e.getMessage());
            result.addProperty("isError", true);
        } catch (Exception e) {
            text.addProperty("text", "工具执行失败：" + e.getMessage());
            result.addProperty("isError", true);
        }
        content.add(text);
        result.add("content", content);
        return result;
    }

    private static JsonObject error(JsonElement id, int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);

        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        if (id != null) response.add("id", id);
        response.add("error", error);
        return response;
    }

    private static void send(HttpExchange exchange, int status, JsonObject body) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
