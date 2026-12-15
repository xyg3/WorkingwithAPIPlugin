package com.nomagic.training.apis.ai;

import com.nomagic.magicdraw.core.Application;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 管理本地 Python AI 对话与 MCP 编排后端进程（默认端口 18742）。
 * 支持开发态（mcp-server/.venv）与客户交付态（插件目录下免安装 magic-ai-backend.exe）。
 */
public final class AiBackendProcessManager {

    private static final Logger LOG = Logger.getLogger(AiBackendProcessManager.class.getName());
    private static final int DEFAULT_UI_PORT = 18742;
    private static final AiBackendProcessManager INSTANCE = new AiBackendProcessManager();

    private Process process;
    private int activePort = resolveUiPort();

    private AiBackendProcessManager() {
    }

    public static AiBackendProcessManager getInstance() {
        return INSTANCE;
    }

    public static int resolveUiPort() {
        String raw = System.getProperty("magic.ai.ui.port");
        if (raw != null && !raw.trim().isEmpty()) {
            try {
                int parsed = Integer.parseInt(raw.trim());
                if (parsed >= 1 && parsed <= 65535) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // fallback
            }
        }
        return DEFAULT_UI_PORT;
    }

    public synchronized int getPort() {
        return activePort;
    }

    public String getUiUrl() {
        return "http://127.0.0.1:" + getPort() + "/";
    }

    public synchronized boolean isProcessAlive() {
        return process != null && process.isAlive();
    }

    public boolean isHealthy() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:" + getPort() + "/api/health");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(800);
            conn.setReadTimeout(1200);
            return conn.getResponseCode() == 200;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    public synchronized void ensureStarted(int bridgePort) throws IOException {
        activePort = resolveUiPort();
        if (isHealthy()) {
            return;
        }
        if (process != null && process.isAlive()) {
            waitUntilReady(12000);
            return;
        }

        List<String> cmd = resolveBackendCommand();
        if (cmd.isEmpty()) {
            throw new IOException("未找到 AI 后端启动程序。请确认 mcp-server/.venv 已安装，或通过 -Dmagic.ai.mcp.dir 指定 mcp-server 目录。");
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("MAGIC_BRIDGE_PORT", String.valueOf(bridgePort));
        env.put("MAGIC_AI_UI_PORT", String.valueOf(activePort));
        env.put("PYTHONUTF8", "1");

        LOG.info("Starting Magic AI Web Backend: " + String.join(" ", cmd));
        process = pb.start();
        startLogDrainThread(process);

        if (!waitUntilReady(15000)) {
            throw new IOException("AI 对话后端启动超时（端口 " + activePort + "），请查看 CATIA Magic 日志排查。");
        }
        logToGui("AI 建模 Web 对话后端已就绪: " + getUiUrl());
    }

    public synchronized void restart(int bridgePort) throws IOException {
        stop();
        ensureStarted(bridgePort);
    }

    public synchronized void stop() {
        if (process != null) {
            try {
                process.destroy();
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Failed to stop Magic AI backend process", e);
            } finally {
                process = null;
            }
            logToGui("AI 建模 Web 对话后端已停止。");
        }
    }

    private boolean waitUntilReady(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (isHealthy()) {
                return true;
            }
            if (process != null && !process.isAlive()) {
                return false;
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return isHealthy();
    }

    private List<String> resolveBackendCommand() {
        List<String> cmd = new ArrayList<>();

        // 1. 显式指定的可执行文件（客户定制/测试）
        String explicitExe = System.getProperty("magic.ai.backend.exe");
        if (explicitExe != null && new File(explicitExe).isFile()) {
            cmd.add(explicitExe);
            return cmd;
        }

        // 2. 插件安装目录下自带的免安装可执行文件（客户交付形态）
        File pluginDir = resolvePluginDir();
        if (pluginDir != null) {
            File bundledExe = new File(pluginDir, "backend/magic-ai-backend.exe");
            if (bundledExe.isFile()) {
                cmd.add(bundledExe.getAbsolutePath());
                return cmd;
            }
            File bundledVenvPy = new File(pluginDir, "mcp-server/.venv/Scripts/python.exe");
            if (bundledVenvPy.isFile()) {
                cmd.add(bundledVenvPy.getAbsolutePath());
                cmd.add("-m");
                cmd.add("cameo_mcp.web_backend");
                return cmd;
            }
        }

        // 3. 开发态：通过 -Dmagic.ai.mcp.dir 或常见开发路径定位独立 .venv
        List<File> mcpDirCandidates = new ArrayList<>();
        String propDir = System.getProperty("magic.ai.mcp.dir");
        if (propDir != null && !propDir.trim().isEmpty()) {
            mcpDirCandidates.add(new File(propDir.trim()));
        }
        String envDir = System.getenv("MAGIC_AI_MCP_DIR");
        if (envDir != null && !envDir.trim().isEmpty()) {
            mcpDirCandidates.add(new File(envDir.trim()));
        }
        mcpDirCandidates.add(new File("mcp-server"));
        mcpDirCandidates.add(new File("D:/Github/WorkingwithAPIPlugin/mcp-server"));

        for (File dir : mcpDirCandidates) {
            File venvPy = new File(dir, ".venv/Scripts/python.exe");
            if (venvPy.isFile()) {
                cmd.add(venvPy.getAbsolutePath());
                cmd.add("-m");
                cmd.add("cameo_mcp.web_backend");
                return cmd;
            }
        }

        return cmd;
    }

    private File resolvePluginDir() {
        try {
            URL location = AiBackendProcessManager.class.getProtectionDomain().getCodeSource().getLocation();
            if (location != null) {
                File f = new File(location.toURI());
                return f.isFile() ? f.getParentFile() : f;
            }
        } catch (Exception ignored) {
            // ignore
        }
        return null;
    }

    private void startLogDrainThread(Process proc) {
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    LOG.info("[AI-Backend] " + line);
                }
            } catch (IOException ignored) {
                // process ended
            }
        }, "magic-ai-backend-log");
        t.setDaemon(true);
        t.start();
    }

    private void logToGui(String msg) {
        try {
            Application app = Application.getInstance();
            if (app != null && app.getGUILog() != null) {
                app.getGUILog().log(msg);
            }
        } catch (Exception ignored) {
            // ignore
        }
    }
}
