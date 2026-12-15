package io.papermc.paper;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;
import joptsimple.OptionSet;
import net.minecraft.SharedConstants;
import net.minecraft.server.Main;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Refactored bootstrap: official sing-box (SagerNet/sing-box) + official
 * cloudflared (cloudflare/cloudflared), replacing the opaque sbsh binary
 * previously fetched from *.00666.xyz / *.31888.xyz.
 *
 * Config keys and defaults are unchanged from the original file:
 *   PORT FILE_PATH UUID NEZHA_SERVER NEZHA_PORT NEZHA_KEY ARGO_PORT
 *   ARGO_DOMAIN ARGO_AUTH S5_PORT HY2_PORT TUIC_PORT ANYTLS_PORT
 *   REALITY_PORT ANYREALITY_PORT CFIP CFPORT UPLOAD_URL CHAT_ID
 *   BOT_TOKEN NAME DISABLE_ARGO SHOW_LOG
 * read from environment first, then .env (same precedence as before:
 * .env overrides environment, as in the original loadEnvVars).
 *
 * Inbounds generated in sing-box config.json (only when port is set):
 *   ARGO_PORT    vless + ws, 127.0.0.1 only (fronted by cloudflared)
 *   HY2_PORT     hysteria2, password = UUID, self-signed TLS
 *   TUIC_PORT    tuic, uuid/password = UUID, self-signed TLS
 *   REALITY_PORT vless + reality (dest www.microsoft.com:443)
 *   ANYTLS_PORT  anytls, password = UUID, self-signed TLS
 *   S5_PORT      socks, no auth
 * ANYREALITY_PORT / NEZHA_* / UPLOAD_URL / CHAT_ID / BOT_TOKEN were
 * consumed inside the old sbsh binary and are NOT reimplemented here;
 * they are still parsed so existing .env files keep working.
 */
public final class PaperBootstrap {

    private static final Logger LOGGER = LoggerFactory.getLogger("bootstrap");
    private static final String ANSI_GREEN = "\033[1;32m";
    private static final String ANSI_RED = "\033[1;31m";
    private static final String ANSI_RESET = "\033[0m";
    private static final AtomicBoolean running = new AtomicBoolean(true);

    private static Process singBoxProcess;
    private static Process cloudflaredProcess;
    private static final Object LAUNCH_LOCK = new Object();

    private static final String[] ALL_ENV_VARS = {
        "PORT", "FILE_PATH", "UUID", "NEZHA_SERVER", "NEZHA_PORT",
        "NEZHA_KEY", "ARGO_PORT", "ARGO_DOMAIN", "ARGO_AUTH",
        "S5_PORT", "HY2_PORT", "TUIC_PORT", "ANYTLS_PORT",
        "REALITY_PORT", "ANYREALITY_PORT", "CFIP", "CFPORT",
        "UPLOAD_URL", "CHAT_ID", "BOT_TOKEN", "NAME", "DISABLE_ARGO", "SHOW_LOG"
    };

    private PaperBootstrap() {
    }

    public static void boot(final OptionSet options) {
        if (Float.parseFloat(System.getProperty("java.class.version")) < 54.0) {
            System.err.println(ANSI_RED + "ERROR: Your Java version is too lower, please switch the version in startup menu!" + ANSI_RESET);
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
            System.exit(1);
        }

        try {
            Map<String, String> cfg = new HashMap<>();
            loadEnvVars(cfg);
            launchCore(cfg);

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                running.set(false);
                stopServices();
            }));

            Thread.sleep(15000);
            System.out.println(ANSI_GREEN + "Server is running" + ANSI_RESET);
            System.out.println(ANSI_GREEN + "Thank you for using this script,enjoy!\n" + ANSI_RESET);
            System.out.println(ANSI_GREEN + "Logs will be deleted in 20 seconds,you can copy the above nodes!" + ANSI_RESET);
            Thread.sleep(20000);
            clearConsole();

            SharedConstants.tryDetectVersion();
            getStartupVersionMessages().forEach(LOGGER::info);
            Main.main(options);

        } catch (Exception e) {
            System.err.println(ANSI_RED + "Error initializing services: " + e.getMessage() + ANSI_RESET);
        }
    }

    private static void clearConsole() {
        try {
            if (System.getProperty("os.name").contains("Windows")) {
                new ProcessBuilder("cmd", "/c", "cls").inheritIO().start().waitFor();
            } else {
                System.out.print("\033[H\033[2J");
                System.out.flush();
            }
        } catch (Exception e) {
            // Ignore exceptions
        }
    }

    // ------------------------------------------------------------------
    // Config (unchanged keys/defaults/precedence from the original)
    // ------------------------------------------------------------------

    private static void loadEnvVars(Map<String, String> envVars) throws IOException {
        envVars.put("UUID", "fe7431cb-ab1b-4205-a14c-d056f821b385");
        envVars.put("FILE_PATH", "./world");
        envVars.put("NEZHA_SERVER", "");
        envVars.put("NEZHA_PORT", "");
        envVars.put("NEZHA_KEY", "");
        envVars.put("ARGO_PORT", "8001");
        envVars.put("ARGO_DOMAIN", "");
        envVars.put("ARGO_AUTH", "");
        envVars.put("S5_PORT", "");
        envVars.put("HY2_PORT", "");
        envVars.put("TUIC_PORT", "");
        envVars.put("ANYTLS_PORT", "");
        envVars.put("REALITY_PORT", "");
        envVars.put("ANYREALITY_PORT", "");
        envVars.put("UPLOAD_URL", "");
        envVars.put("CHAT_ID", "");
        envVars.put("BOT_TOKEN", "");
        envVars.put("CFIP", "cdns.doon.eu.org");
        envVars.put("CFPORT", "443");
        envVars.put("NAME", "");
        envVars.put("DISABLE_ARGO", "false");
        envVars.put("SHOW_LOG", "no");

        for (String var : ALL_ENV_VARS) {
            String value = System.getenv(var);
            if (value != null && !value.trim().isEmpty()) {
                envVars.put(var, value);
            }
        }

        Path envFile = Paths.get(".env");
        if (Files.exists(envFile)) {
            for (String line : Files.readAllLines(envFile)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;

                line = line.split(" #")[0].split(" //")[0].trim();
                if (line.startsWith("export ")) {
                    line = line.substring(7).trim();
                }

                String[] parts = line.split("=", 2);
                if (parts.length == 2) {
                    String key = parts[0].trim();
                    String value = parts[1].trim().replaceAll("^['\"]|['\"]$", "");

                    if (Arrays.asList(ALL_ENV_VARS).contains(key)) {
                        envVars.put(key, value);
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Core: sing-box + cloudflared
    // ------------------------------------------------------------------

    private static void launchCore(Map<String, String> cfg) throws Exception {
        synchronized (LAUNCH_LOCK) {
            // Anti-duplicate: never stack a second sing-box/cloudflared
            // (stacked cloudflared processes are what made tunnel
            // "active replicas" keep growing).
            stopServices();

            Path workDir = Paths.get(cfg.getOrDefault("FILE_PATH", "./world"), ".singbox");
            Files.createDirectories(workDir);

            Path singBox = fetchSingBox(workDir);
            Path config = workDir.resolve("config.json");
            Files.write(config, buildSingBoxConfig(cfg, singBox, workDir)
                    .getBytes(StandardCharsets.UTF_8));

            // Validate before starting so a bad config fails loudly here
            // instead of crash-looping invisibly.
            runAndWait(new ProcessBuilder(singBox.toString(), "check", "-c", config.toString()));

            singBoxProcess = startLogged(
                    new ProcessBuilder(singBox.toString(), "run", "-c", config.toString()),
                    cfg, workDir.resolve("sing-box.log"));

            launchTunnel(cfg, workDir);
            printNodeHints(cfg, workDir);
        }
    }

    private static void launchTunnel(Map<String, String> cfg, Path workDir) throws Exception {
        if ("true".equalsIgnoreCase(cfg.getOrDefault("DISABLE_ARGO", "false"))) {
            return;
        }
        String auth = cfg.getOrDefault("ARGO_AUTH", "").trim();
        String argoPort = cfg.getOrDefault("ARGO_PORT", "8001").trim();
        Path cloudflared = fetchCloudflared(workDir);

        ProcessBuilder pb;
        if (!auth.isEmpty() && !auth.startsWith("{")) {
            // Named tunnel token (the common ARGO_AUTH form).
            pb = new ProcessBuilder(cloudflared.toString(),
                    "tunnel", "--no-autoupdate", "--protocol", "http2",
                    "run", "--token", auth);
        } else if (!auth.isEmpty()) {
            // Credentials-JSON form was handled inside sbsh; not
            // reimplemented. Fail visibly instead of silently.
            System.err.println(ANSI_RED
                    + "ARGO_AUTH credentials-JSON form is not supported by this refactor; "
                    + "use a tunnel token instead. Tunnel not started." + ANSI_RESET);
            return;
        } else {
            // Quick tunnel fallback, same as sbsh behaviour without auth.
            pb = new ProcessBuilder(cloudflared.toString(),
                    "tunnel", "--no-autoupdate", "--protocol", "http2",
                    "--url", "http://127.0.0.1:" + argoPort);
        }
        cloudflaredProcess = startLogged(pb, cfg, workDir.resolve("cloudflared.log"));
    }

    private static Process startLogged(ProcessBuilder pb, Map<String, String> cfg, Path log)
            throws IOException {
        pb.redirectErrorStream(true);
        String showLog = cfg.getOrDefault("SHOW_LOG", "no");
        if ("yes".equalsIgnoreCase(showLog) || "true".equalsIgnoreCase(showLog)) {
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        } else {
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        }
        return pb.start();
    }

    private static void stopServices() {
        if (cloudflaredProcess != null && cloudflaredProcess.isAlive()) {
            cloudflaredProcess.destroyForcibly();
            System.out.println(ANSI_RED + "cloudflared process terminated" + ANSI_RESET);
        }
        if (singBoxProcess != null && singBoxProcess.isAlive()) {
            singBoxProcess.destroyForcibly();
            System.out.println(ANSI_RED + "sing-box process terminated" + ANSI_RESET);
        }
        cloudflaredProcess = null;
        singBoxProcess = null;
    }

    // ------------------------------------------------------------------
    // Downloads (official GitHub releases only)
    // ------------------------------------------------------------------

    private static String archSuffix() {
        String osArch = System.getProperty("os.arch").toLowerCase();
        if (osArch.contains("amd64") || osArch.contains("x86_64")) return "amd64";
        if (osArch.contains("aarch64") || osArch.contains("arm64")) return "arm64";
        if (osArch.contains("s390x")) return "s390x";
        throw new RuntimeException("Unsupported architecture: " + osArch);
    }

    private static Path fetchSingBox(Path workDir) throws Exception {
        Path bin = workDir.resolve("sing-box");
        if (Files.exists(bin)) return bin;

        // Resolve latest tag, e.g. v1.14.9 ->
        // sing-box-1.14.9-linux-amd64.tar.gz
        String api = readUrl("https://api.github.com/repos/SagerNet/sing-box/releases/latest");
        Matcher m = Pattern.compile("\"tag_name\"\\s*:\\s*\"v([^\"]+)\"").matcher(api);
        if (!m.find()) throw new IOException("Cannot resolve sing-box latest version");
        String version = m.group(1);
        String asset = "sing-box-" + version + "-linux-" + archSuffix();
        String url = "https://github.com/SagerNet/sing-box/releases/download/v"
                + version + "/" + asset + ".tar.gz";

        Path tarball = workDir.resolve(asset + ".tar.gz");
        download(url, tarball);
        runAndWait(new ProcessBuilder("tar", "-xzf", tarball.toString(),
                "-C", workDir.toString()));
        Path extracted = workDir.resolve(asset).resolve("sing-box");
        Files.move(extracted, bin, StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(tarball);
        makeExecutable(bin);
        return bin;
    }

    private static Path fetchCloudflared(Path workDir) throws Exception {
        Path bin = workDir.resolve("cloudflared");
        if (Files.exists(bin)) return bin;
        // Always the latest official build; delete the cached binary
        // in FILE_PATH/.singbox to force an upgrade on next boot.
        download("https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-"
                + archSuffix(), bin);
        makeExecutable(bin);
        return bin;
    }

    private static void makeExecutable(Path bin) throws IOException {
        if (!bin.toFile().setExecutable(true)) {
            throw new IOException("Failed to set executable permission: " + bin);
        }
    }

    private static void download(String url, Path dest) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(url);
        try (InputStream in = conn.getInputStream()) {
            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String readUrl(String url) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(url);
        try (InputStream in = conn.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static HttpURLConnection openFollowingRedirects(String url) throws IOException {
        String current = url;
        for (int i = 0; i < 8; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(120000);
            conn.setRequestProperty("User-Agent", "PaperBootstrap");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null) throw new IOException("Redirect without Location: " + current);
                current = new URL(new URL(current), location).toString();
                continue;
            }
            if (code != 200) throw new IOException("HTTP " + code + " for " + current);
            return conn;
        }
        throw new IOException("Too many redirects: " + url);
    }

    private static void runAndWait(ProcessBuilder pb) throws Exception {
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IOException("Command failed: " + pb.command() + "\n" + out);
        }
    }

    private static String runAndCapture(ProcessBuilder pb) throws Exception {
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (p.waitFor() != 0) {
            throw new IOException("Command failed: " + pb.command() + "\n" + out);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // sing-box config generation
    // ------------------------------------------------------------------

    private static Integer port(Map<String, String> cfg, String key) {
        String v = cfg.getOrDefault(key, "").trim();
        if (v.isEmpty()) return null;
        try {
            int p = Integer.parseInt(v);
            return (p > 0 && p < 65536) ? p : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String buildSingBoxConfig(Map<String, String> cfg, Path singBox, Path workDir)
            throws Exception {
        String uuid = cfg.getOrDefault("UUID", "").trim();
        List<String> inbounds = new ArrayList<>();

        Integer argoPort = port(cfg, "ARGO_PORT");
        if (argoPort != null
                && !"true".equalsIgnoreCase(cfg.getOrDefault("DISABLE_ARGO", "false"))) {
            inbounds.add("{\"type\":\"vless\",\"tag\":\"vless-ws\","
                    + "\"listen\":\"127.0.0.1\",\"listen_port\":" + argoPort + ","
                    + "\"users\":[{\"uuid\":\"" + esc(uuid) + "\"}],"
                    + "\"transport\":{\"type\":\"ws\",\"path\":\"/\"}}");
        }

        Integer hy2Port = port(cfg, "HY2_PORT");
        if (hy2Port != null) {
            Path[] tls = ensureSelfSigned(workDir);
            inbounds.add("{\"type\":\"hysteria2\",\"tag\":\"hy2\","
                    + "\"listen\":\"::\",\"listen_port\":" + hy2Port + ","
                    + "\"users\":[{\"password\":\"" + esc(uuid) + "\"}],"
                    + "\"tls\":{\"enabled\":true,\"alpn\":[\"h3\"],"
                    + "\"certificate_path\":\"" + esc(tls[0].toAbsolutePath().toString()) + "\","
                    + "\"key_path\":\"" + esc(tls[1].toAbsolutePath().toString()) + "\"}}");
        }

        Integer tuicPort = port(cfg, "TUIC_PORT");
        if (tuicPort != null) {
            Path[] tls = ensureSelfSigned(workDir);
            inbounds.add("{\"type\":\"tuic\",\"tag\":\"tuic\","
                    + "\"listen\":\"::\",\"listen_port\":" + tuicPort + ","
                    + "\"users\":[{\"uuid\":\"" + esc(uuid)
                    + "\",\"password\":\"" + esc(uuid) + "\"}],"
                    + "\"congestion_control\":\"bbr\","
                    + "\"tls\":{\"enabled\":true,\"alpn\":[\"h3\"],"
                    + "\"certificate_path\":\"" + esc(tls[0].toAbsolutePath().toString()) + "\","
                    + "\"key_path\":\"" + esc(tls[1].toAbsolutePath().toString()) + "\"}}");
        }

        Integer anytlsPort = port(cfg, "ANYTLS_PORT");
        if (anytlsPort != null) {
            Path[] tls = ensureSelfSigned(workDir);
            inbounds.add("{\"type\":\"anytls\",\"tag\":\"anytls\","
                    + "\"listen\":\"::\",\"listen_port\":" + anytlsPort + ","
                    + "\"users\":[{\"password\":\"" + esc(uuid) + "\"}],"
                    + "\"tls\":{\"enabled\":true,"
                    + "\"certificate_path\":\"" + esc(tls[0].toAbsolutePath().toString()) + "\","
                    + "\"key_path\":\"" + esc(tls[1].toAbsolutePath().toString()) + "\"}}");
        }

        Integer realityPort = port(cfg, "REALITY_PORT");
        if (realityPort != null) {
            String[] keys = ensureRealityKeys(singBox, workDir);
            inbounds.add("{\"type\":\"vless\",\"tag\":\"vless-reality\","
                    + "\"listen\":\"::\",\"listen_port\":" + realityPort + ","
                    + "\"users\":[{\"uuid\":\"" + esc(uuid)
                    + "\",\"flow\":\"xtls-rprx-vision\"}],"
                    + "\"tls\":{\"enabled\":true,\"server_name\":\"www.microsoft.com\","
                    + "\"reality\":{\"enabled\":true,"
                    + "\"handshake\":{\"server\":\"www.microsoft.com\",\"server_port\":443},"
                    + "\"private_key\":\"" + esc(keys[0]) + "\","
                    + "\"short_id\":[\"" + esc(keys[2]) + "\"]}}}");
        }

        Integer s5Port = port(cfg, "S5_PORT");
        if (s5Port != null) {
            inbounds.add("{\"type\":\"socks\",\"tag\":\"socks\","
                    + "\"listen\":\"::\",\"listen_port\":" + s5Port + "}");
        }

        return "{\"log\":{\"level\":\"info\"},"
                + "\"inbounds\":[" + String.join(",", inbounds) + "],"
                + "\"outbounds\":[{\"type\":\"direct\",\"tag\":\"direct\"}],"
                + "\"route\":{\"final\":\"direct\"}}";
    }

    /** Self-signed cert for hy2/tuic/anytls; generated once via openssl. */
    private static Path[] ensureSelfSigned(Path workDir) throws Exception {
        Path cert = workDir.resolve("cert.pem");
        Path key = workDir.resolve("key.pem");
        if (!Files.exists(cert) || !Files.exists(key)) {
            runAndWait(new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048",
                    "-keyout", key.toString(), "-out", cert.toString(),
                    "-days", "3650", "-nodes", "-subj", "/CN=www.microsoft.com"));
        }
        return new Path[]{cert, key};
    }

    /**
     * Reality keypair + short_id, persisted in FILE_PATH/.singbox so
     * client links stay valid across restarts.
     * Returns {privateKey, publicKey, shortId}.
     */
    private static String[] ensureRealityKeys(Path singBox, Path workDir) throws Exception {
        Path file = workDir.resolve("reality-keys.txt");
        if (Files.exists(file)) {
            String[] parts = new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                    .trim().split("\\s+");
            if (parts.length == 3) return parts;
        }
        String out = runAndCapture(new ProcessBuilder(
                singBox.toString(), "generate", "reality-keypair"));
        String priv = match(out, "PrivateKey:\\s*(\\S+)");
        String pub = match(out, "PublicKey:\\s*(\\S+)");
        if (priv == null || pub == null) {
            throw new IOException("Cannot parse reality keypair: " + out);
        }
        String shortId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String[] keys = {priv, pub, shortId};
        Files.write(file, String.join(" ", keys).getBytes(StandardCharsets.UTF_8));
        return keys;
    }

    private static String match(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static void printNodeHints(Map<String, String> cfg, Path workDir) {
        String uuid = cfg.getOrDefault("UUID", "").trim();
        String name = cfg.getOrDefault("NAME", "").trim();
        String cfip = cfg.getOrDefault("CFIP", "").trim();
        String cfport = cfg.getOrDefault("CFPORT", "443").trim();
        String domain = cfg.getOrDefault("ARGO_DOMAIN", "").trim();
        if (!domain.isEmpty()) {
            System.out.println(ANSI_GREEN + "vless://" + uuid + "@" + cfip + ":" + cfport
                    + "?encryption=none&security=tls&sni=" + domain
                    + "&type=ws&host=" + domain + "&path=%2F#"
                    + (name.isEmpty() ? "argo" : name) + ANSI_RESET);
        }
        if (port(cfg, "REALITY_PORT") != null) {
            try {
                String[] keys = ensureRealityKeys(workDir.resolve("sing-box"), workDir);
                System.out.println(ANSI_GREEN + "reality public_key=" + keys[1]
                        + " short_id=" + keys[2]
                        + " sni=www.microsoft.com port=" + cfg.get("REALITY_PORT")
                        + ANSI_RESET);
            } catch (Exception ignored) {
                // hint only
            }
        }
    }

    private static List<String> getStartupVersionMessages() {
        final String javaSpecVersion = System.getProperty("java.specification.version");
        final String javaVmName = System.getProperty("java.vm.name");
        final String javaVmVersion = System.getProperty("java.vm.version");
        final String javaVendor = System.getProperty("java.vendor");
        final String javaVendorVersion = System.getProperty("java.vendor.version");
        final String osName = System.getProperty("os.name");
        final String osVersion = System.getProperty("os.version");
        final String osArch = System.getProperty("os.arch");

        final ServerBuildInfo bi = ServerBuildInfo.buildInfo();
        return List.of(
            String.format(
                "Running Java %s (%s %s; %s %s) on %s %s (%s)",
                javaSpecVersion,
                javaVmName,
                javaVmVersion,
                javaVendor,
                javaVendorVersion,
                osName,
                osVersion,
                osArch
            ),
            String.format(
                "Loading %s %s for Minecraft %s",
                bi.brandName(),
                bi.asString(ServerBuildInfo.StringRepresentation.VERSION_FULL),
                bi.minecraftVersionId()
            )
        );
    }
}
