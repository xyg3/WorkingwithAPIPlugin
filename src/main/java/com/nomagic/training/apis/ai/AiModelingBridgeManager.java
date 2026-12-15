package com.nomagic.training.apis.ai;

import com.claude.cameo.bridge.HttpBridgeServer;
import com.nomagic.magicdraw.core.Application;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 管理 Magic MCP Bridge HTTP 服务的生命周期。
 * 由插件菜单按需启动，并在 CATIA Magic 关闭或用户手动停止时安全释放资源。
 * 默认端口 18741，与已有 Magic-MCP-Hub（默认 18740）完全隔离。
 */
public final class AiModelingBridgeManager {

    private static final Logger LOG = Logger.getLogger(AiModelingBridgeManager.class.getName());
    private static final int DEFAULT_PORT = 18741;
    private static final AiModelingBridgeManager INSTANCE = new AiModelingBridgeManager();

    private HttpBridgeServer server;
    private int activePort = resolveConfiguredPort();
    private boolean running = false;

    private AiModelingBridgeManager() {
    }

    public static AiModelingBridgeManager getInstance() {
        return INSTANCE;
    }

    public static int resolveConfiguredPort() {
        String raw = System.getProperty("magic.mcp.port");
        if (raw == null || raw.trim().isEmpty()) {
            raw = System.getProperty("cameo.mcp.port");
        }
        if (raw == null || raw.trim().isEmpty()) {
            return DEFAULT_PORT;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed >= 1 && parsed <= 65535) {
                return parsed;
            }
        } catch (NumberFormatException e) {
            LOG.log(Level.WARNING, "Invalid magic.mcp.port value: " + raw + ", falling back to " + DEFAULT_PORT, e);
        }
        return DEFAULT_PORT;
    }

    public synchronized boolean isRunning() {
        return running && server != null;
    }

    public synchronized int getPort() {
        return activePort;
    }

    public synchronized void start() throws IOException {
        start(resolveConfiguredPort());
    }

    public synchronized void start(int port) throws IOException {
        if (isRunning()) {
            return;
        }
        HttpBridgeServer newServer = new HttpBridgeServer(port);
        newServer.start();
        this.server = newServer;
        this.activePort = port;
        this.running = true;

        String msg = "AI大模型辅助SysMLv1建模 (Magic MCP Bridge): HTTP 服务已启动，监听地址 http://127.0.0.1:" + port;
        LOG.info(msg);
        logToGui(msg, false);
    }

    public synchronized void stop() {
        if (!running || server == null) {
            return;
        }
        try {
            server.stop();
        } catch (Exception e) {
            LOG.log(Level.WARNING, "停止 Magic MCP Bridge 服务时出现异常", e);
        } finally {
            server = null;
            running = false;
        }
        String msg = "AI大模型辅助SysMLv1建模 (Magic MCP Bridge): HTTP 服务已停止 (端口 " + activePort + ")";
        LOG.info(msg);
        logToGui(msg, false);
    }

    private void logToGui(String message, boolean error) {
        try {
            Application app = Application.getInstance();
            if (app != null && app.getGUILog() != null) {
                if (error) {
                    app.getGUILog().showError(message);
                } else {
                    app.getGUILog().log(message);
                }
            }
        } catch (Exception ignored) {
            // GUI 尚未初始化或正在关闭时忽略
        }
    }
}
