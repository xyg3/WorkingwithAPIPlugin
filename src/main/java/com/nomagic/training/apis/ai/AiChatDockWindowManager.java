package com.nomagic.training.apis.ai;

import com.nomagic.magicdraw.core.Application;
import com.nomagic.magicdraw.core.Project;
import com.nomagic.magicdraw.ui.MainFrame;
import com.nomagic.magicdraw.ui.ProjectWindow;
import com.nomagic.magicdraw.ui.ProjectWindowsManager;
import com.nomagic.magicdraw.ui.WindowComponentInfo;
import com.nomagic.magicdraw.ui.WindowsManager;
import com.nomagic.magicdraw.ui.browser.WindowComponentContent;
import com.nomagic.magicdraw.webbrowser.WebBrowserFactory;
import com.teamdev.jxbrowser.browser.Browser;
import com.teamdev.jxbrowser.view.swing.BrowserView;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Rectangle;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 管理 CATIA Magic 右侧停靠栏（SIDE_EAST）中的 Web AI 对话窗口。
 * 使用 CATIA Magic 2026R2 原生内置的 JxBrowser 8.18.2 (Chromium) 渲染 Web 对话页面。
 */
public final class AiChatDockWindowManager {

    private static final Logger LOG = Logger.getLogger(AiChatDockWindowManager.class.getName());
    public static final String WINDOW_ID = "MAGIC_AI_DEEPSEEK_CHAT_PANEL";
    private static final String WINDOW_TITLE = "AI 建模助手 (DeepSeek)";

    private static final AiChatDockWindowManager INSTANCE = new AiChatDockWindowManager();

    private JPanel rootPanel;
    private JPanel contentCards;
    private CardLayout cardLayout;
    private JLabel statusLabel;
    private Browser browser;
    private BrowserView browserView;
    private Project dockedProject;
    private JFrame fallbackFrame;

    private AiChatDockWindowManager() {
    }

    public static AiChatDockWindowManager getInstance() {
        return INSTANCE;
    }

    /**
     * 打开或激活右侧 AI 对话窗口，并在后台拉起本地桥接与 DeepSeek Web 后端服务。
     */
    public void openAndStartServices() {
        SwingUtilities.invokeLater(() -> {
            ensureUiInitialized();
            showStatusMessage("正在启动 Magic MCP Bridge 与 DeepSeek 对话服务，请稍候...");
            attachOrActivateWindow();

            Thread starter = new Thread(() -> {
                try {
                    AiModelingBridgeManager bridgeManager = AiModelingBridgeManager.getInstance();
                    if (!bridgeManager.isRunning()) {
                        bridgeManager.start();
                    }
                    int bridgePort = bridgeManager.getPort();

                    AiBackendProcessManager backendManager = AiBackendProcessManager.getInstance();
                    backendManager.ensureStarted(bridgePort);
                    String url = backendManager.getUiUrl();

                    SwingUtilities.invokeLater(() -> loadWebUi(url));
                } catch (Exception e) {
                    LOG.log(Level.SEVERE, "Failed to start AI Modeling services", e);
                    SwingUtilities.invokeLater(() -> showStatusMessage(
                            "<html><div style='padding:16px;font-family:Microsoft YaHei;'>"
                                    + "<b style='color:#dc2626;'>AI 建模服务启动失败</b><br><br>"
                                    + escapeHtml(e.getMessage()) + "<br><br>"
                                    + "请点击上方「重启服务」重试，或检查 CATIA Magic 日志。</div></html>"
                    ));
                }
            }, "magic-ai-starter");
            starter.setDaemon(true);
            starter.start();
        });
    }

    private void ensureUiInitialized() {
        if (rootPanel != null) {
            return;
        }
        rootPanel = new JPanel(new BorderLayout());
        rootPanel.setPreferredSize(new Dimension(420, 720));

        // 顶部精简操作栏
        JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 4));
        toolbar.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, java.awt.Color.LIGHT_GRAY));

        JButton btnReload = new JButton("刷新页面");
        btnReload.addActionListener(e -> {
            if (browser != null) {
                browser.navigation().reload();
            } else {
                openAndStartServices();
            }
        });

        JButton btnRestart = new JButton("重启服务");
        btnRestart.addActionListener(e -> restartAllAsync());

        JButton btnStop = new JButton("停止服务");
        btnStop.addActionListener(e -> {
            AiBackendProcessManager.getInstance().stop();
            AiModelingBridgeManager.getInstance().stop();
            showStatusMessage("<html><div style='padding:16px;font-family:Microsoft YaHei;'>"
                    + "AI 建模服务已停止。点击「重启服务」或再次点击菜单即可恢复。</div></html>");
        });

        toolbar.add(btnReload);
        toolbar.add(btnRestart);
        toolbar.add(btnStop);
        rootPanel.add(toolbar, BorderLayout.NORTH);

        cardLayout = new CardLayout();
        contentCards = new JPanel(cardLayout);

        statusLabel = new JLabel("正在初始化...", SwingConstants.CENTER);
        contentCards.add(statusLabel, "status");
        rootPanel.add(contentCards, BorderLayout.CENTER);
    }

    private void loadWebUi(String url) {
        try {
            if (browser == null) {
                browser = WebBrowserFactory.createBrowser();
                browserView = BrowserView.newInstance(browser);
                contentCards.add(browserView, "browser");
            }
            browser.navigation().loadUrl(url);
            cardLayout.show(contentCards, "browser");
            rootPanel.revalidate();
            rootPanel.repaint();
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Failed to initialize JxBrowser view", e);
            showStatusMessage("<html><div style='padding:16px;font-family:Microsoft YaHei;'>"
                    + "<b style='color:#dc2626;'>内置浏览器初始化失败</b><br><br>"
                    + escapeHtml(e.getMessage()) + "<br><br>"
                    + "你仍可在系统浏览器中访问：<br><b>" + escapeHtml(url) + "</b></div></html>");
        }
    }

    private void showStatusMessage(String text) {
        if (statusLabel != null && cardLayout != null && contentCards != null) {
            statusLabel.setText(text);
            cardLayout.show(contentCards, "status");
        }
    }

    private void attachOrActivateWindow() {
        Application app = Application.getInstance();
        MainFrame mainFrame = app != null ? app.getMainFrame() : null;
        Project project = app != null ? app.getProject() : null;

        if (mainFrame != null && project != null) {
            if (fallbackFrame != null) {
                fallbackFrame.setVisible(false);
                fallbackFrame.dispose();
                fallbackFrame = null;
            }
            ProjectWindowsManager pwm = mainFrame.getProjectWindowsManager();
            if (dockedProject != project) {
                WindowComponentInfo info = new WindowComponentInfo(
                        WINDOW_ID,
                        WINDOW_TITLE,
                        null,
                        WindowsManager.SIDE_EAST,
                        WindowsManager.STATE_DOCKED,
                        false
                );
                WindowComponentContent content = new WindowComponentContent() {
                    @Override
                    public Component getWindowComponent() {
                        return rootPanel;
                    }

                    @Override
                    public Component getDefaultFocusComponent() {
                        return browserView != null ? browserView : rootPanel;
                    }
                };
                ProjectWindow window = new ProjectWindow(info, content);
                pwm.addWindow(project, window);
                dockedProject = project;
            }
            pwm.activateWindow(project, WINDOW_ID);
            return;
        }

        // 若尚未打开工程，降级为贴靠在主窗口右侧的独立窗口
        if (fallbackFrame == null) {
            fallbackFrame = new JFrame(WINDOW_TITLE);
            fallbackFrame.setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
            fallbackFrame.getContentPane().setLayout(new BorderLayout());
            fallbackFrame.getContentPane().add(rootPanel, BorderLayout.CENTER);
            if (mainFrame != null) {
                Rectangle b = mainFrame.getBounds();
                int width = 440;
                fallbackFrame.setBounds(b.x + Math.max(0, b.width - width - 16), b.y + 60, width, Math.max(540, b.height - 100));
            } else {
                fallbackFrame.setSize(440, 720);
            }
        }
        fallbackFrame.setVisible(true);
        fallbackFrame.toFront();
    }

    private void restartAllAsync() {
        showStatusMessage("正在重启 Magic MCP Bridge 与 DeepSeek 对话服务...");
        Thread t = new Thread(() -> {
            try {
                AiModelingBridgeManager bridgeManager = AiModelingBridgeManager.getInstance();
                if (!bridgeManager.isRunning()) {
                    bridgeManager.start();
                }
                AiBackendProcessManager backendManager = AiBackendProcessManager.getInstance();
                backendManager.restart(bridgeManager.getPort());
                String url = backendManager.getUiUrl();
                SwingUtilities.invokeLater(() -> loadWebUi(url));
            } catch (Exception e) {
                LOG.log(Level.SEVERE, "Restart AI services failed", e);
                SwingUtilities.invokeLater(() -> showStatusMessage(
                        "<html><div style='padding:16px;font-family:Microsoft YaHei;color:#dc2626;'>"
                                + "重启失败：" + escapeHtml(e.getMessage()) + "</div></html>"));
            }
        }, "magic-ai-restarter");
        t.setDaemon(true);
        t.start();
    }

    public void dispose() {
        SwingUtilities.invokeLater(() -> {
            if (browser != null) {
                try {
                    browser.close();
                } catch (Exception ignored) {
                    // ignore
                }
                browser = null;
                browserView = null;
            }
            if (fallbackFrame != null) {
                fallbackFrame.dispose();
                fallbackFrame = null;
            }
            dockedProject = null;
            rootPanel = null;
        });
    }

    private static String escapeHtml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
