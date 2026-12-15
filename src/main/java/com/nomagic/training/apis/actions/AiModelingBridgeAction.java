package com.nomagic.training.apis.actions;

import com.nomagic.magicdraw.actions.MDAction;
import com.nomagic.training.apis.ai.AiChatDockWindowManager;

import javax.annotation.CheckForNull;
import java.awt.event.ActionEvent;

/**
 * 主菜单入口：点击后在 CATIA Magic 右侧打开内嵌 Web AI 对话窗口（DeepSeek），
 * 并自动启动本地 Magic MCP Bridge 与 DeepSeek 编排服务。
 */
public class AiModelingBridgeAction extends MDAction {

    public AiModelingBridgeAction(@CheckForNull String id, @CheckForNull String name) {
        super(id, name, null, null);
    }

    @Override
    public void updateState() {
        setEnabled(true);
    }

    @Override
    public void actionPerformed(@CheckForNull ActionEvent actionEvent) {
        AiChatDockWindowManager.getInstance().openAndStartServices();
    }
}
