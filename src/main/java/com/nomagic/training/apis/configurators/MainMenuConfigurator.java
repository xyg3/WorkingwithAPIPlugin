package com.nomagic.training.apis.configurators;

import com.nomagic.actions.AMConfigurator;
import com.nomagic.actions.ActionsCategory;
import com.nomagic.actions.ActionsManager;
import com.nomagic.magicdraw.actions.MDActionsCategory;
import com.nomagic.training.apis.actions.ImportIFDefAction;

public class MainMenuConfigurator implements AMConfigurator {
    private final ImportIFDefAction importIFDefAction;

    public MainMenuConfigurator(ImportIFDefAction importInterfaceAction) {
        this.importIFDefAction = importInterfaceAction;
    }

    @Override
    public void configure(ActionsManager actionsManager) {
        // 查找或新建主菜单“自定义功能插件”
        ActionsCategory category = actionsManager.getCategory("CUSTOM_PLUGIN_FEATURES_CATEGORY");
        if (category == null) {
            category = new MDActionsCategory("CUSTOM_PLUGIN_FEATURES_CATEGORY", "自定义功能插件");
            category.setNested(true); // 设置为嵌套菜单，形成顶层主菜单下拉菜单
            actionsManager.addCategory(category);
        }
        category.addAction(importIFDefAction);
    }

    @Override
    public int getPriority() {
        return AMConfigurator.MEDIUM_PRIORITY;
    }
}
