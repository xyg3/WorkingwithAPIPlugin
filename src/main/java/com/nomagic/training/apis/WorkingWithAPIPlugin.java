package com.nomagic.training.apis;

import com.nomagic.magicdraw.actions.ActionsConfiguratorsManager;
import com.nomagic.magicdraw.plugins.Plugin;
import com.nomagic.training.apis.actions.AiModelingBridgeAction;
import com.nomagic.training.apis.actions.ContainmentTreeAction;
import com.nomagic.training.apis.actions.ImportIFDefAction;
import com.nomagic.training.apis.actions.ServiceDefinitionAction;
import com.nomagic.training.apis.ai.AiBackendProcessManager;
import com.nomagic.training.apis.ai.AiChatDockWindowManager;
import com.nomagic.training.apis.ai.AiModelingBridgeManager;
import com.nomagic.training.apis.configurators.BrowserConfigurator;
import com.nomagic.training.apis.configurators.MainMenuConfigurator;


public class WorkingWithAPIPlugin extends Plugin {

    @Override
    public void init() {

        final ActionsConfiguratorsManager manager = ActionsConfiguratorsManager.getInstance();

        BrowserConfigurator browserConfigurator = new BrowserConfigurator(
                new ContainmentTreeAction("containment_tree_id","基于接口声明自动生成触发条件"),
                new ServiceDefinitionAction("service_definition_id", "基于接口声明自动生成服务定义")
        );

        manager.addContainmentBrowserContextConfigurator(browserConfigurator);
        manager.addContainmentBrowserShortcutsConfigurator(browserConfigurator);

        // --- 【新增点】：注册主菜单配置器 ---
        MainMenuConfigurator mainMenuConfigurator = new MainMenuConfigurator(
                new ImportIFDefAction("import_if_def_id", "从外部文件导入接口声明"),
                new AiModelingBridgeAction("ai_modeling_bridge_id", "AI大模型辅助SysMLv1建模 (Magic MCP Bridge)")
        );
        manager.addMainMenuConfigurator(mainMenuConfigurator);

    }

    @Override
    public boolean close() {
        AiChatDockWindowManager.getInstance().dispose();
        AiBackendProcessManager.getInstance().stop();
        AiModelingBridgeManager.getInstance().stop();
        return true;
    }

    @Override
    public boolean isSupported() {
        return true;
    }
}
