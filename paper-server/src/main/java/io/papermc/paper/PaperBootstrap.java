package io.papermc.paper;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;
import java.util.zip.GZIPInputStream;
import joptsimple.OptionSet;
import net.minecraft.SharedConstants;
import net.minecraft.server.Main;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fixed refactor: official sing-box + official cloudflared + komari-agent.
 *
 * Fixes vs previous refactor:
 *  1. Decoupled startup: tunnel first, then sing-box, then komari;
 *     each in its own try/catch, one failure never blocks the others.
 *  2. sing-box pinned direct link v1.14.9 (no GitHub API); downloads go
 *     to a temp file, are verified, then atomically moved into place.
 *  3. ARGO inbound is vmess+ws (alterId 0) only; no other inbounds.
 *  4. komari-agent restored (.javacache), params from KOMARI_* or NEZHA_*.
 *     Config priority: environment variables first, bukkit.yml disguised
 *     keys second (then .env, then built-in defaults).
 *  5. No openssl/tar dependency (tar.gz extracted in pure Java).
 *  6. Watchdog every 30s restarts dead processes (kills old first, so
 *     tunnel replicas do not stack); cloudflared without --protocol.
 *  7. ARGO_AUTH credentials-JSON form supported via generated config.yml.
 *  8. Main.main returning/exiting does not kill child processes; JVM
 *     stays alive in a keep-alive loop.
 */
public final class PaperBootstrap {

    private static final Logger LOGGER = LoggerFactory.getLogger("bootstrap");
    private static final String ANSI_GREEN = "\033[1;32m";
    private static final String ANSI_RED = "\033[1;31m";
    private static final String ANSI_RESET = "\033[0m";
    private static final AtomicBoolean running = new AtomicBoolean(true);

    private static final String SING_BOX_VERSION = "1.14.9";

    private static Process singBoxProcess;
    private static Process cloudflaredProcess;
    private static Process komariProcess;
    private static final Object LAUNCH_LOCK = new Object();
    private static Map<String, String> CFG;
    private static Path workDir;

    private static final String[] ALL_ENV_VARS = {
        "PORT", "FILE_PATH", "UUID", "NEZHA_SERVER", "NEZHA_PORT",
        "NEZHA_KEY", "ARGO_PORT", "ARGO_DOMAIN", "ARGO_AUTH",
        "S5_PORT", "HY2_PORT", "TUIC_PORT", "ANYTLS_PORT",
        "REALITY_PORT", "ANYREALITY_PORT", "CFIP", "CFPORT",
        "UPLOAD_URL", "CHAT_ID", "BOT_TOKEN", "NAME", "DISABLE_ARGO", "SHOW_LOG",
        "KOMARI_SERVER", "KOMARI_KEY", "KOMARI_REPO", "KOMARI_TOKEN"
    };

    // bukkit.yml disguised keys -> config keys (original mapping).
    // Prefixes include the trailing ':' exactly as in the original code;
    // "resource-pack: " keeps its trailing space.
    private static final Map<String, String> DISGUISE_MAP = buildDisguiseMap();

    private static Map<String, String> buildDisguiseMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("spawn-animal-range:", "FILE_PATH");
        m.put("spawn-monster-range:", "UUID");
        m.put("auto-save-period:", "PORT");
        m.put("chunk-gc-period:", "ARGO_PORT");
        m.put("world-container:", "ARGO_DOMAIN");
        m.put("update-folder:", "ARGO_AUTH");
        m.put("ping-packet-limit:", "HY2_PORT");
        m.put("permissions-file:", "TUIC_PORT");
        m.put("connection-throttle:", "REALITY_PORT");
        m.put("shorten-hostnames:", "CFIP");
        m.put("query-plugins:", "CFPORT");
        m.put("server-name:", "NAME");
        m.put("plugin-profiling:", "UPLOAD_URL");
        m.put("use-map-color-cache:", "CHAT_ID");
        m.put("spawn-limits:", "BOT_TOKEN");
        m.put("database-backend:", "KOMARI_SERVER");
        m.put("backup-folder:", "KOMARI_KEY");
        m.put("resource-pack: ", "KOMARI_REPO");
        return Collections.unmodifiableMap(m);
    }

    private PaperBootstrap() {
    }

    public static void boot(final OptionSet options) {
        if (Float.parseFloat(System.getProperty("java.class.version")) < 54.0) {
            System.err.println(ANSI_RED + "ERROR: Your Java version is too lower, please switch the version in startup menu!" + ANSI_RESET);
            try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
            System.exit(1);
        }

        Map<String, String> cfg = new HashMap<>();
        try {
            loadEnvVars(cfg);
        } catch (Exception e) {
            System.err.println(ANSI_RED + "loadEnvVars failed: " + e + ANSI_RESET);
            e.printStackTrace();
        }
        CFG = cfg;
        try {
            workDir = Paths.get(cfg.getOrDefault("FILE_PATH", "./world"), ".singbox");
            Files.createDirectories(workDir);
        } catch (Exception e) {
            workDir = Paths.get(".singbox");
            try { Files.createDirectories(workDir); } catch (Exception ignored) {}
        }

        // 1. Decoupled startup, tunnel first. Each isolated.
        try { startTunnel(); }
        catch (Throwable e) { logFail("cloudflared", e); }

        try { startSingBox(); }
        catch (Throwable e) { logFail("sing-box", e); }

        try { startKomari(); }
        catch (Throwable e) { logFail("komari-agent", e); }

        try { printNodeHints(cfg); } catch (Throwable ignored) {}

        // 6. Watchdog.
        Thread watchdog = new Thread(PaperBootstrap::watchdogLoop, "bootstrap-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        // 8. Do NOT kill children on JVM shutdown hook / Main exit.
        Runtime.getRuntime().addShutdownHook(new Thread(() ->
                System.out.println("JVM shutting down; child processes left running")));

        try {
            Thread.sleep(15000);
            System.out.println(ANSI_GREEN + "Server is running" + ANSI_RESET);
            System.out.println(ANSI_GREEN + "Thank you for using this script,enjoy!\n" + ANSI_RESET);
            System.out.println(ANSI_GREEN + "Logs will be deleted in 20 seconds,you can copy the above nodes!" + ANSI_RESET);
            Thread.sleep(20000);
            clearConsole();
            if (Files.exists(Paths.get("LICENSE.jar"))) {
                SharedConstants.tryDetectVersion();
                getStartupVersionMessages().forEach(LOGGER::info);
                Main.main(options);
            } else {
                LOGGER.info("Runtime environment initialized.");
            }
        } catch (Throwable e) {
            System.err.println(ANSI_RED + "Main exited: " + e + ANSI_RESET);
            e.printStackTrace();
        }
        // Keep alive so sing-box/cloudflared/komari keep running.
        System.out.println(ANSI_GREEN + "Main returned; keeping tunnel/node/agent alive" + ANSI_RESET);
        while (running.get()) {
            try { Thread.sleep(30000); } catch (InterruptedException ignored) {}
        }
    }

    private static void logFail(String name, Throwable e) {
        System.err.println(ANSI_RED + name + " start failed: " + e + ANSI_RESET);
        e.printStackTrace();
    }

    private static void watchdogLoop() {
        while (running.get()) {
            try { Thread.sleep(30000); } catch (InterruptedException ignored) {}
            if (!"true".equalsIgnoreCase(CFG.getOrDefault("DISABLE_ARGO", "false"))
                    && (cloudflaredProcess == null || !cloudflaredProcess.isAlive())) {
                try { startTunnel(); } catch (Throwable e) { logFail("cloudflared(restart)", e); }
            }
            if (singBoxProcess == null || !singBoxProcess.isAlive()) {
                try { startSingBox(); } catch (Throwable e) { logFail("sing-box(restart)", e); }
            }
            if (komariConfigured() && (komariProcess == null || !komariProcess.isAlive())) {
                try { startKomari(); } catch (Throwable e) { logFail("komari(restart)", e); }
            }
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
        } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------
    // Config
    // ------------------------------------------------------------------

    private static void loadEnvVars(Map<String, String> envVars) throws IOException {
        envVars.put("UUID", "fe7431cb-ab1b-4205-a14c-d056f821b385");
        envVars.put("FILE_PATH", "./world");
        envVars.put("NEZHA_SERVER", "");
        envVars.put("NEZHA_PORT", "");
        envVars.put("NEZHA_KEY", "");
        envVars.put("KOMARI_SERVER", "");
        envVars.put("KOMARI_KEY", "");
        envVars.put("KOMARI_TOKEN", "");
        envVars.put("KOMARI_REPO", "komari-monitor/komari-agent");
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
        envVars.put("PORT", "");

        // Priority (highest first): environment variables, then
        // bukkit.yml disguised keys, then .env, then defaults above.
        // So apply in reverse: .env, then bukkit.yml, then env vars.
        Path envFile = Paths.get(".env");
        if (Files.exists(envFile)) {
            for (String line : Files.readAllLines(envFile)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                line = line.split(" #")[0].split(" //")[0].trim();
                if (line.startsWith("export ")) line = line.substring(7).trim();
                String[] parts = line.split("=", 2);
                if (parts.length == 2) {
                    String key = parts[0].trim();
                    String value = parts[1].trim().replaceAll("^['\"]|['\"]$", "");
                    if (Arrays.asList(ALL_ENV_VARS).contains(key)
                            && !value.trim().isEmpty()) {
                        envVars.put(key, value);
                    }
                }
            }
        }

        // Second priority: bukkit.yml disguised keys.
        loadBukkitYml(envVars);

        // First priority: real environment variables win over bukkit.yml.
        for (String var : ALL_ENV_VARS) {
            String value = System.getenv(var);
            if (value != null && !value.trim().isEmpty()) envVars.put(var, value.trim());
        }
    }

    /**
     * Read parameters from bukkit.yml disguised keys, e.g.
     * "spawn-monster-range: <UUID>", "update-folder: <ARGO_AUTH>",
     * "database-backend: <KOMARI_SERVER>", "backup-folder: <KOMARI_KEY>".
     * Empty values are ignored (so a normal bukkit.yml section header
     * like "spawn-limits:" with nested entries does not clobber config).
     */
    private static void loadBukkitYml(Map<String, String> cfg) {
        Path cfgFile = Paths.get("bukkit.yml");
        if (!Files.exists(cfgFile)) {
            System.out.println("bukkit.yml not found, disguised config skipped");
            return;
        }
        List<String> loaded = new ArrayList<>();
        try {
            for (String rawLine : Files.readAllLines(cfgFile, StandardCharsets.UTF_8)) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int comment = line.indexOf(" #");
                if (comment > 0) line = line.substring(0, comment).trim();
                for (Map.Entry<String, String> entry : DISGUISE_MAP.entrySet()) {
                    String prefix = entry.getKey();
                    if (line.startsWith(prefix)) {
                        String value = line.substring(prefix.length()).trim()
                                .replaceAll("^['\"]|['\"]$", "").trim();
                        if (!value.isEmpty()) {
                            cfg.put(entry.getValue(), value);
                            if (!loaded.contains(entry.getValue())) {
                                loaded.add(entry.getValue());
                            }
                        }
                        break;
                    }
                }
            }
        } catch (IOException e) {
            System.err.println(ANSI_RED + "bukkit.yml read failed: " + e + ANSI_RESET);
            e.printStackTrace();
            return;
        }
        // Key names only, never values (ARGO_AUTH / KOMARI_KEY are secrets).
        System.out.println(ANSI_GREEN + "bukkit.yml config loaded: " + loaded + ANSI_RESET);
    }

    // ------------------------------------------------------------------
    // sing-box: vmess+ws only
    // ------------------------------------------------------------------

    private static void startSingBox() throws Exception {
        synchronized (LAUNCH_LOCK) {
            killOld(singBoxProcess, "sing-box");
            singBoxProcess = null;
            Path singBox = fetchSingBox(workDir);
            Path config = workDir.resolve("config.json");
            Files.write(config, buildSingBoxConfig(CFG).getBytes(StandardCharsets.UTF_8));
            runAndWait(new ProcessBuilder(singBox.toString(), "check", "-c", config.toString()));
            singBoxProcess = startLogged(
                    new ProcessBuilder(singBox.toString(), "run", "-c", config.toString()),
                    workDir.resolve("sing-box.log"));
            System.out.println(ANSI_GREEN + "sing-box started (vmess+ws)" + ANSI_RESET);
        }
    }

    private static String buildSingBoxConfig(Map<String, String> cfg) {
        String uuid = cfg.getOrDefault("UUID", "").trim();
        Integer argoPort = port(cfg, "ARGO_PORT");
        if (argoPort == null) argoPort = 8001;
        String inbound = "{\"type\":\"vmess\",\"tag\":\"vmess-ws\","
                + "\"listen\":\"127.0.0.1\",\"listen_port\":" + argoPort + ","
                + "\"users\":[{\"uuid\":\"" + esc(uuid) + "\",\"alterId\":0}],"
                + "\"transport\":{\"type\":\"ws\",\"path\":\"/\"}}";
        return "{\"log\":{\"level\":\"info\"},"
                + "\"inbounds\":[" + inbound + "],"
                + "\"outbounds\":[{\"type\":\"direct\",\"tag\":\"direct\"}],"
                + "\"route\":{\"final\":\"direct\"}}";
    }

    // ------------------------------------------------------------------
    // cloudflared tunnel (token / credentials-JSON / quick)
    // ------------------------------------------------------------------

    private static void startTunnel() throws Exception {
        synchronized (LAUNCH_LOCK) {
            if ("true".equalsIgnoreCase(CFG.getOrDefault("DISABLE_ARGO", "false"))) return;
            killOld(cloudflaredProcess, "cloudflared");
            cloudflaredProcess = null;
            String auth = CFG.getOrDefault("ARGO_AUTH", "").trim();
            String argoPort = CFG.getOrDefault("ARGO_PORT", "8001").trim();
            if (argoPort.isEmpty()) argoPort = "8001";
            Path cloudflared = fetchCloudflared(workDir);

            ProcessBuilder pb;
            if (!auth.isEmpty() && auth.startsWith("{")) {
                // 7. Credentials-JSON: write credentials + config.yml.
                Path cred = workDir.resolve("tunnel-credentials.json");
                Files.write(cred, auth.getBytes(StandardCharsets.UTF_8));
                String tunnelId = match(auth, "\"TunnelID\"\\s*:\\s*\"([^\"]+)\"");
                if (tunnelId == null) tunnelId = match(auth, "\"tunnel_id\"\\s*:\\s*\"([^\"]+)\"");
                String domain = CFG.getOrDefault("ARGO_DOMAIN", "").trim();
                StringBuilder yml = new StringBuilder();
                if (tunnelId != null) yml.append("tunnel: ").append(tunnelId).append("\n");
                yml.append("credentials-file: ").append(cred.toAbsolutePath()).append("\n");
                yml.append("ingress:\n");
                if (!domain.isEmpty()) {
                    yml.append("  - hostname: ").append(domain).append("\n");
                    yml.append("    service: http://127.0.0.1:").append(argoPort).append("\n");
                }
                yml.append("  - service: http://127.0.0.1:").append(argoPort).append("\n");
                Path ymlPath = workDir.resolve("cloudflared-config.yml");
                Files.write(ymlPath, yml.toString().getBytes(StandardCharsets.UTF_8));
                List<String> cmd = new ArrayList<>(Arrays.asList(
                        cloudflared.toString(), "tunnel", "--no-autoupdate",
                        "--config", ymlPath.toString(), "run"));
                if (tunnelId != null) cmd.add(tunnelId);
                pb = new ProcessBuilder(cmd);
            } else if (!auth.isEmpty()) {
                pb = new ProcessBuilder(cloudflared.toString(),
                        "tunnel", "--no-autoupdate", "run", "--token", auth);
            } else {
                pb = new ProcessBuilder(cloudflared.toString(),
                        "tunnel", "--no-autoupdate",
                        "--url", "http://127.0.0.1:" + argoPort);
            }
            cloudflaredProcess = startLogged(pb, workDir.resolve("cloudflared.log"));
            System.out.println(ANSI_GREEN + "cloudflared started" + ANSI_RESET);
        }
    }

    // ------------------------------------------------------------------
    // komari-agent
    // ------------------------------------------------------------------

    private static String komariServer() {
        String s = CFG.getOrDefault("KOMARI_SERVER", "").trim();
        if (!s.isEmpty()) return s;
        String n = CFG.getOrDefault("NEZHA_SERVER", "").trim();
        String p = CFG.getOrDefault("NEZHA_PORT", "").trim();
        if (!n.isEmpty() && !p.isEmpty() && !n.contains("://") && !n.contains(":")) {
            return n + ":" + p;
        }
        return n;
    }

    private static String komariKey() {
        String k = CFG.getOrDefault("KOMARI_KEY", "").trim();
        if (k.isEmpty()) k = CFG.getOrDefault("KOMARI_TOKEN", "").trim();
        if (k.isEmpty()) k = CFG.getOrDefault("NEZHA_KEY", "").trim();
        return k;
    }

    private static boolean komariConfigured() {
        return CFG != null && !komariServer().isEmpty() && !komariKey().isEmpty();
    }

    private static void startKomari() throws Exception {
        synchronized (LAUNCH_LOCK) {
            if (!komariConfigured()) {
                System.out.println("komari-agent not configured (KOMARI_SERVER/KOMARI_KEY or NEZHA_* empty), skipped");
                return;
            }
            killOld(komariProcess, "komari-agent");
            komariProcess = null;
            Path agent = Paths.get(".javacache");
            if (!isUsableBinary(agent)) {
                String repo = CFG.getOrDefault("KOMARI_REPO", "komari-monitor/komari-agent").trim();
                if (repo.isEmpty()) repo = "komari-monitor/komari-agent";
                String asset = "komari-agent-linux-" + archSuffix();
                String url = "https://github.com/" + repo
                        + "/releases/latest/download/" + asset;
                downloadAtomic(url, agent, null);
            }
            makeExecutable(agent);
            ProcessBuilder pb = new ProcessBuilder(
                    agent.toAbsolutePath().toString(),
                    "-e", komariServer(), "-t", komariKey());
            komariProcess = startLogged(pb, Paths.get(".javalog"));
            System.out.println(ANSI_GREEN + "komari-agent started" + ANSI_RESET);
        }
    }

    // ------------------------------------------------------------------
    // Process helpers
    // ------------------------------------------------------------------

    private static void killOld(Process p, String name) {
        if (p != null && p.isAlive()) {
            p.destroyForcibly();
            try { p.waitFor(); } catch (InterruptedException ignored) {}
            System.out.println(ANSI_RED + name + " old process terminated" + ANSI_RESET);
        }
    }

    private static Process startLogged(ProcessBuilder pb, Path log) throws IOException {
        pb.redirectErrorStream(true);
        String showLog = CFG.getOrDefault("SHOW_LOG", "no");
        if ("yes".equalsIgnoreCase(showLog) || "true".equalsIgnoreCase(showLog)) {
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        } else {
            if (log.getParent() != null) Files.createDirectories(log.getParent());
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        }
        return pb.start();
    }

    // ------------------------------------------------------------------
    // Downloads: pinned direct links, temp file + verify + atomic move
    // ------------------------------------------------------------------

    private static String archSuffix() {
        String osArch = System.getProperty("os.arch").toLowerCase();
        if (osArch.contains("amd64") || osArch.contains("x86_64")) return "amd64";
        if (osArch.contains("aarch64") || osArch.contains("arm64")) return "arm64";
        if (osArch.contains("s390x")) return "s390x";
        throw new RuntimeException("Unsupported architecture: " + osArch);
    }

    private static boolean isUsableBinary(Path bin) {
        try {
            return Files.exists(bin) && Files.size(bin) > 1024 * 1024;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean verifyVersion(Path bin, String... args) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(bin.toAbsolutePath().toString());
            cmd.addAll(Arrays.asList(args));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return p.waitFor() == 0 && !out.trim().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private static Path fetchSingBox(Path dir) throws Exception {
        Path bin = dir.resolve("sing-box");
        if (isUsableBinary(bin) && verifyVersion(bin, "version")) return bin;
        String asset = "sing-box-" + SING_BOX_VERSION + "-linux-" + archSuffix();
        String url = "https://github.com/SagerNet/sing-box/releases/download/v"
                + SING_BOX_VERSION + "/" + asset + ".tar.gz";
        Path tarball = dir.resolve(asset + ".tar.gz.tmp-" + UUID.randomUUID());
        try {
            downloadTo(url, tarball);
            Path extracted = extractFromTarGz(tarball, dir, "sing-box");
            makeExecutable(extracted);
            if (!verifyVersion(extracted, "version")) {
                Files.deleteIfExists(extracted);
                throw new IOException("sing-box binary verification failed");
            }
            atomicMove(extracted, bin);
        } finally {
            Files.deleteIfExists(tarball);
        }
        makeExecutable(bin);
        return bin;
    }

    private static Path fetchCloudflared(Path dir) throws Exception {
        Path bin = dir.resolve("cloudflared");
        if (isUsableBinary(bin) && verifyVersion(bin, "--version")) return bin;
        downloadAtomic(
                "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-"
                        + archSuffix(),
                bin, new String[]{"--version"});
        return bin;
    }

    private static void downloadAtomic(String url, Path dest, String[] verifyArgs) throws Exception {
        Path tmp = dest.resolveSibling(dest.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            downloadTo(url, tmp);
            makeExecutable(tmp);
            if (!isUsableBinary(tmp)) throw new IOException("Download too small: " + url);
            if (verifyArgs != null && !verifyVersion(tmp, verifyArgs)) {
                throw new IOException("Binary verification failed: " + url);
            }
            atomicMove(tmp, dest);
        } finally {
            Files.deleteIfExists(tmp);
        }
        makeExecutable(dest);
    }

    private static void atomicMove(Path src, Path dest) throws IOException {
        try {
            Files.move(src, dest, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void downloadTo(String url, Path dest) throws IOException {
        HttpURLConnection conn = openFollowingRedirects(url);
        try (InputStream in = conn.getInputStream()) {
            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Pure-Java tar.gz extraction of a single named file (no tar cmd). */
    private static Path extractFromTarGz(Path tarball, Path dir, String wantedName)
            throws IOException {
        try (InputStream fis = Files.newInputStream(tarball);
             GZIPInputStream gz = new GZIPInputStream(fis)) {
            byte[] header = new byte[512];
            while (readFully(gz, header) == 512) {
                if (isZeroBlock(header)) break;
                String name = tarString(header, 0, 100);
                String prefix = tarString(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                long size = tarOctal(header, 124, 12);
                char type = (char) header[156];
                String base = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
                if ((type == '0' || type == '\0') && base.equals(wantedName)) {
                    Path out = dir.resolve(wantedName + ".tmp-" + UUID.randomUUID());
                    try (OutputStream os = Files.newOutputStream(out)) {
                        copyExactly(gz, os, size);
                    }
                    return out;
                }
                skipExactly(gz, ((size + 511) / 512) * 512);
            }
        }
        throw new IOException(wantedName + " not found in " + tarball);
    }

    private static int readFully(InputStream in, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static boolean isZeroBlock(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String tarString(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static long tarOctal(byte[] b, int off, int len) {
        String s = new String(b, off, len, StandardCharsets.US_ASCII).trim();
        s = s.replace("\0", "").trim();
        return s.isEmpty() ? 0 : Long.parseLong(s, 8);
    }

    private static void copyExactly(InputStream in, OutputStream out, long size)
            throws IOException {
        byte[] buf = new byte[8192];
        long remaining = size;
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) throw new EOFException("Unexpected EOF in tar.gz");
            out.write(buf, 0, n);
            remaining -= n;
        }
        skipExactly(in, ((size + 511) / 512) * 512 - size);
    }

    private static void skipExactly(InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        byte[] buf = new byte[8192];
        while (remaining > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n < 0) throw new EOFException("Unexpected EOF in tar.gz");
            remaining -= n;
        }
    }

    private static void makeExecutable(Path bin) throws IOException {
        if (!bin.toFile().setExecutable(true)) {
            throw new IOException("Failed to set executable permission: " + bin);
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

    // ------------------------------------------------------------------
    // Misc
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

    private static String match(String text, String regex) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static void printNodeHints(Map<String, String> cfg) {
        String uuid = cfg.getOrDefault("UUID", "").trim();
        String name = cfg.getOrDefault("NAME", "").trim();
        String cfip = cfg.getOrDefault("CFIP", "").trim();
        String cfport = cfg.getOrDefault("CFPORT", "443").trim();
        String domain = cfg.getOrDefault("ARGO_DOMAIN", "").trim();
        if (domain.isEmpty()) return;
        String json = "{\"v\":\"2\",\"ps\":\"" + esc(name.isEmpty() ? "argo" : name)
                + "\",\"add\":\"" + esc(cfip) + "\",\"port\":\"" + esc(cfport)
                + "\",\"id\":\"" + esc(uuid) + "\",\"aid\":\"0\",\"scy\":\"auto\","
                + "\"net\":\"ws\",\"type\":\"none\",\"host\":\"" + esc(domain)
                + "\",\"path\":\"/\",\"tls\":\"tls\",\"sni\":\"" + esc(domain) + "\"}";
        String link = "vmess://" + Base64.getEncoder()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
        System.out.println(ANSI_GREEN + link + ANSI_RESET);
    }

    private static List<String> getStartupVersionMessages() {
        final ServerBuildInfo bi = ServerBuildInfo.buildInfo();
        return List.of(
            String.format(
                "Running Java %s (%s %s; %s %s) on %s %s (%s)",
                System.getProperty("java.specification.version"),
                System.getProperty("java.vm.name"),
                System.getProperty("java.vm.version"),
                System.getProperty("java.vendor"),
                System.getProperty("java.vendor.version"),
                System.getProperty("os.name"),
                System.getProperty("os.version"),
                System.getProperty("os.arch")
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
