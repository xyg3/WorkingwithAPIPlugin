package com.claude.cameo.bridge.util;

import com.dassault_systemes.modeler.foundation.diagram.ylayout.DiagramLayouter;
import com.nomagic.magicdraw.core.Application;
import com.nomagic.magicdraw.core.Project;
import com.nomagic.magicdraw.properties.PropertyManager;
import com.nomagic.magicdraw.uml.symbols.DiagramPresentationElement;
import com.nomagic.magicdraw.uml.symbols.PresentationElement;
import com.nomagic.magicdraw.uml.symbols.PropertyBasedPresentationElement;

import java.lang.reflect.Method;

/**
 * Cross-version compatibility helpers for CATIA Magic 2024x and 2026x APIs.
 */
public final class CameoApiCompat {

    private CameoApiCompat() {
    }

    public static PropertyManager getPropertyManager(PresentationElement pe) {
        if (pe == null) {
            return null;
        }
        if (pe instanceof PropertyBasedPresentationElement) {
            return ((PropertyBasedPresentationElement) pe).getPropertyManager();
        }
        try {
            Method m = pe.getClass().getMethod("getPropertyManager");
            Object result = m.invoke(pe);
            if (result instanceof PropertyManager) {
                return (PropertyManager) result;
            }
        } catch (Exception ignored) {
            // Fall through
        }
        return null;
    }

    public static PropertyManager clonePropertyManager(PresentationElement pe) {
        PropertyManager pm = getPropertyManager(pe);
        if (pm == null) {
            throw new IllegalStateException("Presentation element does not expose a PropertyManager: "
                    + (pe != null ? pe.getClass().getName() : "null"));
        }
        return pm.clone();
    }

    public static boolean layoutDiagram(DiagramPresentationElement dpe, boolean showMessage) {
        if (dpe == null) {
            return false;
        }
        // CATIA Magic 2024x direct API
        try {
            Method m = dpe.getClass().getMethod("layout", boolean.class);
            Object res = m.invoke(dpe, showMessage);
            return Boolean.TRUE.equals(res);
        } catch (NoSuchMethodException ignored) {
            // Fall through to 2026x DiagramLayouter API
        } catch (Exception e) {
            throw new RuntimeException("Diagram layout failed: " + e.getMessage(), e);
        }

        // CATIA Magic 2026x DiagramLayouter API
        DiagramLayouter<?> layouter = dpe.getDefaultDiagramLayouter();
        if (layouter == null || !layouter.canLayout(dpe)) {
            return false;
        }
        return layouter.layout(dpe, null);
    }

    public static boolean isDiagramWindowOpen(DiagramPresentationElement dpe) {
        if (dpe == null) {
            return false;
        }
        for (String methodName : new String[]{"isDiagramWindowOpen", "isOpened"}) {
            try {
                Method m = dpe.getClass().getMethod(methodName);
                Object res = m.invoke(dpe);
                if (res instanceof Boolean) {
                    return (Boolean) res;
                }
            } catch (Exception ignored) {
                // Try next
            }
        }
        try {
            Method m = dpe.getClass().getMethod("getDiagramWindow");
            return m.invoke(dpe) != null;
        } catch (Exception ignored) {
            // Fall through
        }
        return isDiagramWindowActive(dpe) || dpe.isLoaded();
    }

    public static boolean isDiagramWindowActive(DiagramPresentationElement dpe) {
        if (dpe == null) {
            return false;
        }
        try {
            Method m = dpe.getClass().getMethod("isDiagramWindowActive");
            Object res = m.invoke(dpe);
            if (res instanceof Boolean) {
                return (Boolean) res;
            }
        } catch (Exception ignored) {
            // Fall through to active diagram comparison
        }
        try {
            Application app = Application.getInstance();
            Project project = app != null ? app.getProject() : null;
            return project != null && project.getActiveDiagram() == dpe;
        } catch (Exception ignored) {
            return false;
        }
    }
}
