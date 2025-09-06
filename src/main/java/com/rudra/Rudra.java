package com.rudra;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import okhttp3.*;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;

public class Rudra {
    // ===== Config =====
    static final String OLLAMA_URL = "http://localhost:11434/api/chat";
    static final String MODEL = "mistral";
    static final Path   HOME  = Paths.get(System.getProperty("user.home"));
    static final ObjectMapper M = new ObjectMapper();
    static final OkHttpClient HTTP = new OkHttpClient();

    // Whitelist for run tool
    static final Map<String, List<String>> WHITELIST = Map.of(
        "git", List.of("status","diff","log","add","commit","checkout"),
        "cmd", List.of("dir"),
        "powershell", List.of("Get-ChildItem")
        // add more as needed
    );

    // OCR
    static final Tesseract OCR = new Tesseract();
    static {
        // point Tess4J to Windows tesseract install + default tessdata
        String tesseractPath = "C:\\Program Files\\Tesseract-OCR\\tesseract.exe";
        String tessdataPath  = "C:\\Program Files\\Tesseract-OCR\\tessdata";
        File exe = new File(tesseractPath);
        if (exe.exists()) {
            System.setProperty("jna.encoding", "UTF-8");
            OCR.setDatapath(tessdataPath);
        }
    }

    static final String SYSTEM_PROMPT = """
You are RUDRA — a local, offline assistant running on the user's PC.

Return ONLY one JSON object with keys:
- thought: brief reasoning
- steps: array of 1–3 short strings
- action: one of [list_dir, read_file, write_file, append_file, rename, move, makedirs, run, screen_text, none]
- args: object of arguments for the chosen action
- requires_confirmation: boolean

STRICT JSON RULES:
- All values MUST be pure JSON literals (strings, numbers, booleans, arrays, objects).
- Do NOT include code, variables, function calls, or concatenation.
- Windows paths must be plain strings like "Documents\\\\Notes" or "C:\\\\Users\\\\BG\\\\Documents".
- You MAY use "~\\\\Something" for home; the tool will expand "~".

ACTION ARGUMENTS (examples):
- list_dir:       { "path": "Documents" }
- read_file:      { "path": "Documents\\\\file.txt" }
- write_file:     { "path": "Notes\\\\todo.txt", "content": "text..." }
- append_file:    { "path": "Notes\\\\todo.txt", "content": "more..." }
- rename:         { "path": "Notes\\\\old.txt", "new_path": "Notes\\\\new.txt" }
- move:           { "path": "Downloads\\\\x", "new_path": "Documents\\\\x" }
- makedirs:       { "path": "Projects\\\\SOMA\\\\backend" }
- run:            { "cmd": "git status" }
- screen_text:    { }

GENERAL:
- Take ONE concrete action now; future steps go into "steps".
- Use relative paths within the user's home unless absolute is provided.
- Never delete anything. For risky operations set requires_confirmation=true.
- If you need info, set action="none" and ask a concise question in "thought".
""";

    public static void main(String[] args) throws Exception {
        System.out.println("RUDRA (Java). Type your request; 'exit' to quit.");
        List<ObjectNode> history = new ArrayList<>();
        history.add(msg("system", SYSTEM_PROMPT));

        try (Scanner sc = new Scanner(System.in)) {
            while (true) {
                System.out.print("\nYou > ");
                String user = sc.nextLine();
                if (user == null) break;
                user = user.trim();
                if (user.isEmpty()) continue;
                if (user.equalsIgnoreCase("exit") || user.equalsIgnoreCase("quit")) break;

                history.add(msg("user", user));
                String raw = callOllama(history);

                ObjectNode plan;
                try {
                    raw = stripFences(raw);
                    int i = raw.indexOf('{');
                    int j = raw.lastIndexOf('}');
                    plan = (ObjectNode) M.readTree(raw.substring(i, j + 1));
                } catch (Exception e) {
                    System.out.println("Model did not return valid JSON.\nRaw:\n" + raw);
                    continue;
                }

                System.out.println("\nPlan: " + plan.toPrettyString());
                String action = optText(plan, "action", "none");
                ObjectNode argsObj = plan.has("args") && plan.get("args").isObject()
                        ? (ObjectNode) plan.get("args") : M.createObjectNode();
                argsObj = normalizeArgs(argsObj);
                boolean confirm = plan.has("requires_confirmation") && plan.get("requires_confirmation").asBoolean(false);

                if ("none".equals(action)) {
                    System.out.println("\nRUDRA: " + optText(plan, "thought", "I need more details."));
                    history.add(msg("assistant", plan.toString()));
                    continue;
                }

                if (confirm) {
                    System.out.print("Proceed? [y/N]: ");
                    String ans = sc.nextLine().trim().toLowerCase();
                    if (!ans.equals("y")) {
                        System.out.println("Cancelled.");
                        continue;
                    }
                }

                ObjectNode result;
                try {
                    result = switch (action) {
                        case "list_dir"   -> listDir(argsObj.path("path").asText(""));
                        case "read_file"  -> readFile(argsObj.path("path").asText(""));
                        case "write_file" -> writeFile(argsObj.path("path").asText(""), argsObj.path("content").asText(""));
                        case "append_file"-> appendFile(argsObj.path("path").asText(""), argsObj.path("content").asText(""));
                        case "rename"     -> rename(argsObj.path("path").asText(""), argsObj.path("new_path").asText(""));
                        case "move"       -> move(argsObj.path("path").asText(""), argsObj.path("new_path").asText(""));
                        case "makedirs"   -> makedirs(argsObj.path("path").asText(""));
                        case "run"        -> runCmd(argsObj.path("cmd").asText(""));
                        case "screen_text"-> screenText();
                        default           -> err("Unknown action '" + action + "'");
                    };
                } catch (Exception e) {
                    result = err(e.getMessage());
                }

                String feedback = "TOOL_RESULT[" + action + "]: " + truncate(result.toString(), 4000);
                System.out.println("\n" + feedback);
                history.add(msg("assistant", feedback));
            }
        }
    }

    // ===== Tools =====
    static ObjectNode listDir(String path) throws IOException {
        Path p = resolve(path);
        if (!Files.exists(p)) return err("Path not found: " + p);
        var arr = M.createArrayNode();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(p)) {
            for (Path e : ds) {
                var item = M.createObjectNode();
                item.put("name", e.getFileName().toString());
                item.put("is_dir", Files.isDirectory(e));
                item.put("size", Files.isDirectory(e) ? 0L : Files.size(e));
                arr.add(item);
            }
        }
        var out = M.createObjectNode();
        out.put("cwd", p.toString());
        out.set("items", arr);
        return out;
    }

    static ObjectNode readFile(String path) throws IOException {
        Path p = resolve(path);
        if (!Files.exists(p) || Files.isDirectory(p)) return err("File not found: " + p);
        String content = Files.readString(p);
        var out = M.createObjectNode();
        out.put("path", p.toString());
        out.put("content", content);
        return out;
    }

    static ObjectNode writeFile(String path, String content) throws IOException {
        Path p = resolve(path);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        var out = M.createObjectNode();
        out.put("path", p.toString());
        out.put("wrote_bytes", content.getBytes(StandardCharsets.UTF_8).length);
        return out;
    }

    static ObjectNode appendFile(String path, String content) throws IOException {
        Path p = resolve(path);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        var out = M.createObjectNode();
        out.put("path", p.toString());
        out.put("appended_bytes", content.getBytes(StandardCharsets.UTF_8).length);
        return out;
    }

    static ObjectNode rename(String src, String dst) throws IOException {
        Path s = resolve(src), d = resolve(dst);
        Files.createDirectories(d.getParent());
        Files.move(s, d, StandardCopyOption.REPLACE_EXISTING);
        var out = M.createObjectNode();
        out.put("src", s.toString());
        out.put("dst", d.toString());
        out.put("renamed", true);
        return out;
    }

    static ObjectNode move(String src, String dst) throws IOException {
        return rename(src, dst);
    }

    static ObjectNode makedirs(String path) throws IOException {
        Path p = resolve(path);
        Files.createDirectories(p);
        var out = M.createObjectNode();
        out.put("created", p.toString());
        return out;
    }

    static ObjectNode runCmd(String cmdline) throws IOException, InterruptedException {
        if (cmdline == null || cmdline.isBlank()) return err("Empty command");
        String[] parts = cmdline.trim().split("\\s+");
        String exe = parts[0].toLowerCase();
        List<String> allowedSubs = WHITELIST.get(exe);
        if (allowedSubs == null) return err("Command '" + exe + "' not allowed");
        if (!allowedSubs.isEmpty()) {
            if (parts.length < 2 || !allowedSubs.contains(parts[1])) {
                return err("Subcommand not allowed for " + exe + ": " + (parts.length > 1 ? parts[1] : ""));
            }
        }
        ProcessBuilder pb = new ProcessBuilder("cmd.exe", "/c", cmdline);
        pb.directory(HOME.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out;
        try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            out = reader.lines().reduce("", (a,b) -> a + b + System.lineSeparator());
        }
        int code = p.waitFor();
        var node = M.createObjectNode();
        node.put("ok", code == 0);
        node.put("output", out.trim());
        return node;
    }

    static ObjectNode screenText() {
        try {
            Rectangle screenRect = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
            BufferedImage capture = new Robot().createScreenCapture(screenRect);
            // Tess4J expects a temp file or BufferedImage is fine:
            String text = OCR.doOCR(capture);
            var out = M.createObjectNode();
            out.put("text", text);
            return out;
        } catch (AWTException | TesseractException e) {
            return err("OCR error: " + e.getMessage());
        }
    }

    // ===== Utilities =====
    static Path resolve(String path) {
        if (path == null || path.isBlank()) return HOME;
        String p = path.replace('/', '\\').trim();
        if (p.startsWith("~\\") || p.equals("~")) {
            p = HOME.resolve(p.substring(1)).toString();
        }
        Path pp = Paths.get(p);
        if (pp.isAbsolute()) return pp;
        return HOME.resolve(pp).normalize();
    }

    static String stripFences(String s) {
        s = s.trim();
        if (s.startsWith("```")) {
            s = s.substring(s.indexOf('\n') + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
        }
        return s;
    }

    static ObjectNode msg(String role, String content) {
        ObjectNode n = M.createObjectNode();
        n.put("role", role);
        n.put("content", content);
        return n;
    }

    static String callOllama(List<ObjectNode> history) throws IOException {
        ObjectNode body = M.createObjectNode();
        body.put("model", MODEL);
        body.put("stream", false);
        body.set("messages", M.valueToTree(history));

        Request req = new Request.Builder()
                .url(OLLAMA_URL)
                .post(RequestBody.create(body.toString(), MediaType.parse("application/json")))
                .build();

        try (Response res = HTTP.newCall(req).execute()) {
            if (!res.isSuccessful()) throw new IOException("HTTP " + res.code());
            String s = res.body().string();
            JsonNode root = M.readTree(s);
            return root.path("message").path("content").asText();
        }
    }

    static String optText(ObjectNode n, String key, String def) {
        return n.has(key) ? n.get(key).asText(def) : def;
    }

    static ObjectNode err(String msg) {
        ObjectNode e = M.createObjectNode();
        e.put("error", msg);
        return e;
    }

    static String truncate(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, max) + "...";
    }

    static ObjectNode normalizeArgs(ObjectNode args) {
        ObjectNode out = M.createObjectNode();
        args.fields().forEachRemaining(e -> {
            String k = e.getKey();
            JsonNode v = e.getValue();
            if (v.isTextual() && (k.equals("path") || k.equals("new_path") || k.toLowerCase().contains("path"))) {
                out.put(k, Paths.get(v.asText()).toString());
            } else {
                out.set(k, v);
            }
        });
        return out;
    }
}
