package com.nomagic.training.apis.configurators;

import com.nomagic.training.apis.actions.ContainmentTreeAction;
import com.nomagic.training.apis.actions.ServiceDefinitionAction;
import com.nomagic.actions.AMConfigurator;
import com.nomagic.actions.ActionsManager;
import com.nomagic.magicdraw.actions.BrowserContextAMConfigurator;
import com.nomagic.magicdraw.actions.MDActionsCategory;
import com.nomagic.magicdraw.ui.browser.Tree;

public class BrowserConfigurator implements BrowserContextAMConfigurator,AMConfigurator {
    final ContainmentTreeAction containmentTreeAction;
    final ServiceDefinitionAction serviceDefinitionAction;

    public BrowserConfigurator(ContainmentTreeAction containmentTreeAction,
                               ServiceDefinitionAction serviceDefinitionAction) {
        this.containmentTreeAction = containmentTreeAction;
        this.serviceDefinitionAction = serviceDefinitionAction;
    }

    @Override
    public void configure(ActionsManager actionsManager, Tree tree) {
        configure(actionsManager);
    }

    @Override
    public void configure(ActionsManager actionsManager) {
        final MDActionsCategory category = new MDActionsCategory("Browser Configurator Example",
                "Browser Configurator Example");
        category.addAction(containmentTreeAction);
        category.addAction(serviceDefinitionAction);
        actionsManager.addCategory(0,category);
    }

    @Override
    public int getPriority() {
        return AMConfigurator.MEDIUM_PRIORITY;
    }
}

