import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 设备能力节点（2026-12-11）：跑在机主自己电脑上的一个小进程。
 *
 * <p>它做两件事：向服务器要活（长轮询）、把活干完再把结果回传。第一版只有两个只读能力，
 * 因为读文件失败重试是安全的，写文件和执行命令不是——**先证明通路，再开放危险动作**。
 *
 * <p><b>为什么是单文件、零依赖</b>：这个进程要能在他任何一台机器上直接
 * {@code java DeviceNode.java} 跑起来，多一个 jar 依赖就多一次"这台机器上没有 Maven"。
 * 所以 HTTP 用 JDK 自带的 {@link HttpClient}，JSON 用一个够用的手写解析器。
 *
 * <p><b>为什么节点自己也校验路径</b>：服务端看不见这台机器的磁盘，它的路径检查只能是形式上的。
 * **真正的边界必须在能碰到文件的那一侧**——所以这里的 {@code DEVICE_ROOTS} 是最后一道闸，
 * 服务端再怎么要求，越出根目录一律拒绝。两侧各校验一次是刻意的，不是冗余。
 *
 * <p>环境变量：
 * <pre>
 *   SERVER_URL    必填，如 https://你的域名
 *   DEVICE_TOKEN  必填，与服务端 agent.device.token 一致
 *   DEVICE_ROOTS  必填，允许访问的根目录，多个用 ; 或 , 分隔（如 C:\Users\me\Desktop;C:\Users\me\Documents）
 *   DEVICE_ID     可选，默认取主机名
 *   DEVICE_NAME   可选，人看的名字，默认同 DEVICE_ID
 * </pre>
 */
public class DeviceNode {

    private static final String CAP_LIST_DIR = "list_dir";
    private static final String CAP_READ_TEXT_FILE = "read_text_file";

    private final String serverUrl;
    private final String token;
    private final String nodeId;
    private final String nodeName;
    private final List<Path> roots;
    private final HttpClient http;

    private DeviceNode(String serverUrl, String token, String nodeId, String nodeName, List<Path> roots) {
        this.serverUrl = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
        this.token = token;
        this.nodeId = nodeId;
        this.nodeName = nodeName;
        this.roots = roots;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public static void main(String[] args) throws Exception {
        String server = env("SERVER_URL", "");
        String token = env("DEVICE_TOKEN", "");
        String rawRoots = env("DEVICE_ROOTS", "");
        if (server.isBlank() || token.isBlank() || rawRoots.isBlank()) {
            System.err.println("缺少环境变量：SERVER_URL / DEVICE_TOKEN / DEVICE_ROOTS 三个都必须给。");
            System.err.println("示例：");
            System.err.println("  $env:SERVER_URL='https://你的域名'");
            System.err.println("  $env:DEVICE_TOKEN='与服务器 agent.device.token 一致'");
            System.err.println("  $env:DEVICE_ROOTS='C:\\Users\\33721\\Desktop'");
            System.err.println("  java DeviceNode.java");
            System.exit(2);
        }
        String host = hostname();
        String id = env("DEVICE_ID", host);
        String name = env("DEVICE_NAME", id);
        List<Path> roots = parseRoots(rawRoots);
        if (roots.isEmpty()) {
            System.err.println("DEVICE_ROOTS 里没有一个可用的目录。");
            System.exit(2);
        }
        System.out.println("设备节点启动：id=" + id + " name=" + name + " server=" + server);
        for (Path root : roots) {
            System.out.println("  允许访问：" + root);
        }
        new DeviceNode(server, token, id, name, roots).loop();
    }

    private void loop() throws InterruptedException {
        int consecutiveFailures = 0;
        while (true) {
            try {
                Map<String, Object> task = poll();
                consecutiveFailures = 0;
                if (task == null) {
                    continue;
                }
                handle(task);
            } catch (IOException | RuntimeException failure) {
                consecutiveFailures++;
                long backoff = Math.min(30_000L, 1_000L * consecutiveFailures);
                System.err.println("[" + Instant.now() + "] 轮询/执行异常（连续 " + consecutiveFailures
                        + " 次），" + backoff + "ms 后重试：" + failure);
                Thread.sleep(backoff);
            }
        }
    }

    /** 长轮询：服务端挂起最多 25 秒；204 表示这轮没活 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> poll() throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("nodeId", nodeId);
        body.put("name", nodeName);
        body.put("platform", platform());
        body.put("capabilities", List.of(CAP_LIST_DIR, CAP_READ_TEXT_FILE));
        HttpRequest request = newRequest("/api/device/poll")
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() == 204) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw new IOException("poll 返回 " + response.statusCode() + "：" + snippet(response.body()));
        }
        Object parsed = Json.parse(response.body());
        return parsed instanceof Map ? (Map<String, Object>) parsed : null;
    }

    @SuppressWarnings("unchecked")
    private void handle(Map<String, Object> task) throws IOException, InterruptedException {
        String requestId = string(task.get("requestId"));
        String capability = string(task.get("capability"));
        Map<String, Object> arguments = task.get("arguments") instanceof Map
                ? (Map<String, Object>) task.get("arguments")
                : Map.of();

        String content;
        String error = null;
        try {
            content = switch (capability == null ? "" : capability) {
                case CAP_LIST_DIR -> listDir(string(arguments.get("path")), intOf(arguments.get("maxEntries"), 200));
                case CAP_READ_TEXT_FILE -> readTextFile(string(arguments.get("path")),
                        intOf(arguments.get("maxBytes"), 65536));
                default -> throw new UnsupportedOperationException("不支持的设备能力：" + capability);
            };
        } catch (Exception failure) {
            content = "";
            error = failure.getMessage() == null ? failure.toString() : failure.getMessage();
            System.out.println("[" + Instant.now() + "] " + requestId + " " + capability + " 失败：" + error);
        }
        if (error == null) {
            System.out.println("[" + Instant.now() + "] " + requestId + " " + capability + " 成功（"
                    + content.length() + " 字符）");
        }
        postResult(requestId, error == null, content, error);
    }

    private void postResult(String requestId, boolean ok, String content, String error)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requestId", requestId);
        body.put("ok", ok);
        body.put("content", content);
        body.put("error", error == null ? "" : error);
        HttpRequest request = newRequest("/api/device/result")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            // 结果回不去就是"服务端不知道这件事做完了"——必须吵出来，不能静默
            System.err.println("结果回传失败 " + response.statusCode() + "：" + snippet(response.body()));
        }
    }

    // ---------------- 能力实现 ----------------

    private String listDir(String rawPath, int maxEntries) throws IOException {
        Path dir = resolveInsideRoots(rawPath);
        if (!Files.isDirectory(dir)) {
            throw new IOException("不是目录：" + dir);
        }
        List<String> lines = new ArrayList<>();
        lines.add("目录：" + dir);
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> entries = stream.sorted().limit(maxEntries + 1L).toList();
            boolean truncated = entries.size() > maxEntries;
            if (truncated) {
                entries = entries.subList(0, maxEntries);
            }
            for (Path entry : entries) {
                boolean directory = Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS);
                String size = directory ? "-" : humanSize(Files.size(entry));
                String modified = Instant.ofEpochMilli(Files.getLastModifiedTime(entry).toMillis()).toString();
                lines.add((directory ? "[目录] " : "[文件] ") + entry.getFileName() + "  " + size + "  " + modified);
            }
            if (truncated) {
                lines.add("……超过 " + maxEntries + " 条，已截断");
            }
            if (lines.size() == 1) {
                lines.add("（空目录）");
            }
        }
        return String.join("\n", lines);
    }

    private String readTextFile(String rawPath, int maxBytes) throws IOException {
        Path file = resolveInsideRoots(rawPath);
        if (!Files.isRegularFile(file)) {
            throw new IOException("不是普通文件：" + file);
        }
        long size = Files.size(file);
        byte[] bytes;
        try (var in = Files.newInputStream(file)) {
            bytes = in.readNBytes(maxBytes);
        }
        int probeLength = Math.min(bytes.length, 8192);
        for (int i = 0; i < probeLength; i++) {
            if (bytes[i] == 0) {
                throw new IOException("这看起来是二进制文件（读到 NUL 字节），不按文本返回");
            }
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        String header = "文件：" + file + "（" + humanSize(size) + (bytes.length < size ? "，已截断到前 "
                + humanSize(bytes.length) : "") + "）\n";
        return header + text;
    }

    /**
     * 路径闸门：解析成真实路径（消除 {@code ..} 与符号链接），然后必须落在某个根目录之内。
     *
     * <p>这里用真实路径而不是字符串前缀比较——{@code C:\data2} 以 {@code C:\data} 为前缀，
     * 单纯 {@code startsWith} 会把它放进门里。
     */
    private Path resolveInsideRoots(String rawPath) throws IOException {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IOException("路径为空");
        }
        Path candidate = Paths.get(rawPath.trim());
        if (!candidate.isAbsolute()) {
            throw new IOException("只接受绝对路径：" + rawPath);
        }
        Path real = candidate.toRealPath();
        for (Path root : roots) {
            if (real.startsWith(root)) {
                return real;
            }
        }
        throw new IOException("路径不在允许访问的目录内：" + real + "（允许：" + roots + "）");
    }

    // ---------------- 杂项 ----------------

    private HttpRequest.Builder newRequest(String path) {
        return HttpRequest.newBuilder(URI.create(serverUrl + path))
                .header("X-Agent-Device-Token", token)
                .header("Content-Type", "application/json;charset=UTF-8");
    }

    private static List<Path> parseRoots(String raw) {
        List<Path> parsed = new ArrayList<>();
        for (String piece : raw.split("[;,]")) {
            String trimmed = piece.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            try {
                Path path = Paths.get(trimmed);
                if (Files.isDirectory(path)) {
                    parsed.add(path.toRealPath());
                } else {
                    System.err.println("跳过不存在的根目录：" + trimmed);
                }
            } catch (IOException failure) {
                System.err.println("跳过无法解析的根目录：" + trimmed + "：" + failure.getMessage());
            }
        }
        return parsed;
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String hostname() {
        String name = System.getenv("COMPUTERNAME");
        if (name == null || name.isBlank()) {
            name = System.getenv("HOSTNAME");
        }
        return name == null || name.isBlank() ? "device" : name;
    }

    private static String platform() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT) + "/"
                + System.getProperty("os.arch", "");
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static int intOf(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value == null ? fallback : Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static String snippet(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= 200 ? body : body.substring(0, 200) + "…";
    }

    // ---------------- 够用的 JSON ----------------

    /** 只处理这套协议用到的子集：对象、数组、字符串、数字、true/false/null */
    static final class Json {

        private final String source;
        private int index;

        private Json(String source) {
            this.source = source;
        }

        static Object parse(String text) {
            Json json = new Json(text == null ? "" : text);
            json.skipWhitespace();
            Object value = json.readValue();
            json.skipWhitespace();
            return value;
        }

        private Object readValue() {
            if (index >= source.length()) {
                throw new IllegalArgumentException("JSON 提前结束");
            }
            char c = source.charAt(index);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't' -> readLiteral("true", Boolean.TRUE);
                case 'f' -> readLiteral("false", Boolean.FALSE);
                case 'n' -> readLiteral("null", null);
                default -> readNumber();
            };
        }

        private Map<String, Object> readObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            index++; // {
            skipWhitespace();
            if (peek() == '}') {
                index++;
                return map;
            }
            while (true) {
                skipWhitespace();
                String key = readString();
                skipWhitespace();
                expect(':');
                skipWhitespace();
                map.put(key, readValue());
                skipWhitespace();
                char next = peek();
                if (next == ',') {
                    index++;
                    continue;
                }
                expect('}');
                return map;
            }
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            index++; // [
            skipWhitespace();
            if (peek() == ']') {
                index++;
                return list;
            }
            while (true) {
                skipWhitespace();
                list.add(readValue());
                skipWhitespace();
                char next = peek();
                if (next == ',') {
                    index++;
                    continue;
                }
                expect(']');
                return list;
            }
        }

        private String readString() {
            expect('"');
            StringBuilder builder = new StringBuilder();
            while (index < source.length()) {
                char c = source.charAt(index++);
                if (c == '"') {
                    return builder.toString();
                }
                if (c != '\\') {
                    builder.append(c);
                    continue;
                }
                char escape = source.charAt(index++);
                switch (escape) {
                    case 'n' -> builder.append('\n');
                    case 'r' -> builder.append('\r');
                    case 't' -> builder.append('\t');
                    case 'b' -> builder.append('\b');
                    case 'f' -> builder.append('\f');
                    case 'u' -> {
                        builder.append((char) Integer.parseInt(source.substring(index, index + 4), 16));
                        index += 4;
                    }
                    default -> builder.append(escape);
                }
            }
            throw new IllegalArgumentException("字符串未闭合");
        }

        private Object readNumber() {
            int start = index;
            while (index < source.length() && "-+.eE0123456789".indexOf(source.charAt(index)) >= 0) {
                index++;
            }
            String raw = source.substring(start, index);
            if (raw.contains(".") || raw.contains("e") || raw.contains("E")) {
                return Double.parseDouble(raw);
            }
            return Long.parseLong(raw);
        }

        private Object readLiteral(String literal, Object value) {
            if (!source.startsWith(literal, index)) {
                throw new IllegalArgumentException("非法字面量 @" + index);
            }
            index += literal.length();
            return value;
        }

        private void skipWhitespace() {
            while (index < source.length() && Character.isWhitespace(source.charAt(index))) {
                index++;
            }
        }

        private char peek() {
            if (index >= source.length()) {
                throw new IllegalArgumentException("JSON 提前结束");
            }
            return source.charAt(index);
        }

        private void expect(char expected) {
            if (peek() != expected) {
                throw new IllegalArgumentException("期望 " + expected + " 实际 " + peek() + " @" + index);
            }
            index++;
        }
    }

    private static String toJson(Map<String, Object> body) {
        StringBuilder builder = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            builder.append(quote(entry.getKey())).append(':').append(valueJson(entry.getValue()));
        }
        return builder.append('}').toString();
    }

    private static String valueJson(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Boolean || value instanceof Number) {
            return String.valueOf(value);
        }
        if (value instanceof List<?> list) {
            StringBuilder builder = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    builder.append(',');
                }
                builder.append(valueJson(list.get(i)));
            }
            return builder.append(']').toString();
        }
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> casted = (Map<String, Object>) map;
            return toJson(casted);
        }
        return quote(String.valueOf(value));
    }

    private static String quote(String text) {
        StringBuilder builder = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> builder.append("\\\"");
                case '\\' -> builder.append("\\\\");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                case '\t' -> builder.append("\\t");
                default -> {
                    if (c < 0x20) {
                        builder.append(String.format("\\u%04x", (int) c));
                    } else {
                        builder.append(c);
                    }
                }
            }
        }
        return builder.append('"').toString();
    }
}
