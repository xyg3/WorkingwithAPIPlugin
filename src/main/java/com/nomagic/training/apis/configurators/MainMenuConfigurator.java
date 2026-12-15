package com.nomagic.training.apis.configurators;

import com.nomagic.actions.AMConfigurator;
import com.nomagic.actions.ActionsCategory;
import com.nomagic.actions.ActionsManager;
import com.nomagic.magicdraw.actions.MDAction;
import com.nomagic.magicdraw.actions.MDActionsCategory;
import com.nomagic.training.apis.actions.ImportIFDefAction;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class MainMenuConfigurator implements AMConfigurator {
    private final List<MDAction> actions;

    public MainMenuConfigurator(ImportIFDefAction importInterfaceAction) {
        this.actions = Collections.singletonList(importInterfaceAction);
    }

    public MainMenuConfigurator(MDAction... actions) {
        this.actions = actions == null ? Collections.emptyList() : Arrays.asList(actions);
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
        for (MDAction action : actions) {
            if (action != null) {
                category.addAction(action);
            }
        }
    }

    @Override
    public int getPriority() {
        return AMConfigurator.MEDIUM_PRIORITY;
    }
}
