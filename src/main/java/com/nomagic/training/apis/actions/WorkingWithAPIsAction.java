package com.nomagic.training.apis.actions;

import com.nomagic.magicdraw.actions.ActionsGroups;
import com.nomagic.magicdraw.actions.MDAction;
import com.nomagic.magicdraw.core.Application;
import com.nomagic.magicdraw.core.Project;
import com.nomagic.magicdraw.core.project.ProjectsManager;

import javax.annotation.CheckForNull;
import java.awt.event.ActionEvent;

public class WorkingWithAPIsAction extends MDAction {
    public WorkingWithAPIsAction() {
    super("working_with_api_action", "Working with API", null,
            ActionsGroups.ANY_PROJECT_OPENED_RELATED);
       }

    @Override
    public void actionPerformed(@CheckForNull ActionEvent actionEvent) {

          //1. Working with Project and Application
        applicationAndProject();
    }


    private void applicationAndProject() {
        Application application = Application.getInstance();
        ProjectsManager projectsManager = Application.getInstance().getProjectsManager();
        Project project = application.getProject();
        if (project != null) {
            System.out.println("Project is " + project.getName());
        } else {
            System.out.println("project is null");
        }

        System.out.println("Environment option: " +
                application.getEnvironmentOptions().getPathVariablesOptions().getName());
        System.out.println("Application MainFrame: " + application.getMainFrame().getName());
    }
}
