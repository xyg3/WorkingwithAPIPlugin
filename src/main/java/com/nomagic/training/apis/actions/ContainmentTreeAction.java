package com.nomagic.training.apis.actions;

import com.nomagic.magicdraw.core.Application;
import com.nomagic.magicdraw.core.Project;
import com.nomagic.magicdraw.openapi.uml.SessionManager;
import com.nomagic.magicdraw.ui.browser.Node;
import com.nomagic.magicdraw.ui.browser.Tree;
import com.nomagic.magicdraw.ui.browser.actions.DefaultBrowserAction;
import com.nomagic.uml2.ext.jmi.helpers.StereotypesHelper;
import com.nomagic.uml2.ext.magicdraw.classes.mdinterfaces.Interface;
import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.*;
import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Class;
import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Package;
import com.nomagic.uml2.ext.magicdraw.commonbehaviors.mdcommunications.Signal;
import com.nomagic.uml2.impl.ElementsFactory;


import javax.annotation.CheckForNull;
import javax.swing.*;
import java.awt.event.ActionEvent;

import java.util.*;
import java.util.stream.Collectors;

public class ContainmentTreeAction extends DefaultBrowserAction {
    //private static final String TO_BE_DEL_SUFFIX = "_ToBeDel";

    public ContainmentTreeAction(@CheckForNull String id,
                                 @CheckForNull String name) {
        super(id, name, KeyStroke.getKeyStroke("control shift T"), null);

    }

    @Override
    public void actionPerformed(@CheckForNull ActionEvent actionEvent) {

        //1. Working with Project and Application
        InterfaceToSignal();
    }

    @Override
    public void updateState() {
        setEnabled(getTree() != null && getTree().getSelectedNode() != null && getTree().getSelectedNode().getUserObject() instanceof Package);
    }

    private void InterfaceToSignal() {
        Project project = Application.getInstance().getProject();
        if (project == null) return;

        // 获取选中的元素
        ElementsFactory factory = project.getElementsFactory();

        final Tree tree = getTree();
        if (tree != null) {
            final Node[] selectedNodes = tree.getSelectedNodes();
            for (Node node : selectedNodes) {
                final Object userObject = node.getUserObject();
                if (userObject instanceof Package) {
                    //Package sourcePkg = (Package) selected;
                    // 获取当前所选Package的父容器
                    Element parentOwner = ((Package) userObject).getOwner();

                    // 在该父容器下检查是否已存在“触发条件”的Package,根据返回值的情况进行操作
                    Object status = checkSignalPackageStatus(parentOwner);
                    Package newParentPkg = null;

                    // 根据返回值处理逻辑
                    if (status instanceof Boolean) {
                        if ((Boolean) status) {
                            // 返回 true：不存在该包，生成与所选Package同级的新Package，命名为“触发条件”，此为父包
                            newParentPkg = factory.createPackageInstance();
                            newParentPkg.setName("触发条件");
                            newParentPkg.setOwner(parentOwner);
                        } else {
                            // 返回 false：存在且不为空，什么也不做
                            //Application.getInstance().getGUILog().log("跳过操作：已存在非空的‘触发条件’包。");
                            //continue;


                            // 找到已存在且不为空的“触发条件”Package
                            for (Element child : parentOwner.getOwnedElement()) {
                                if (child instanceof Package) {
                                    Package pkg = (Package) child;
                                    if ("触发条件".equals(pkg.getName())) {
                                        if (!pkg.getOwnedElement().isEmpty()) {
                                            newParentPkg = pkg;

                                            processInterfaceIncrementally(project, factory, (Package) userObject, newParentPkg);
                                        }
                                    }
                                }
                            }
                            continue;
                        }
                    } else if (status instanceof Package) {
                        // 返回 pkg：存在但为空，直接使用该对象
                        newParentPkg = (Package) status;
                        Application.getInstance().getGUILog().log("使用已存在的空‘触发条件’包。");
                    }

                    // 遍历 Package 下的所有子元素
                    for (Element child : ((Package) userObject).getOwnedElement()) {
                        if (isInterfaceOrInterfaceBlock(child)) {
                            processInterface(project, factory, (NamedElement) child, newParentPkg);
                        }
                    }
                }
            }
        }
    }

    /**
     * 基于所选接口声明的Package，检查其中是否已存在触发条件的Package，可能有三种情况：
     * 1. 触发条件Pkg存在且不为空:返回false
     * 2. 触发条件Pkg存在且为空：返回pkg对象
     * 3. 触发条件Pkg不存在：返回true
     */
    private Object checkSignalPackageStatus(Element parentContainer) {
        if (parentContainer == null) {
            return true;
        }

        // 遍历父容器下拥有的所有子元素
        for (Element child : parentContainer.getOwnedElement()) {
            // 检查元素是否为 Package 类型
            if (child instanceof Package) {
                Package pkg = (Package) child;

                // 判断 Package 名称是否匹配
                if ("触发条件".equals(pkg.getName())) {
                    // 情况 1: 存在且不为空，返回 Package 对象
                    if (!pkg.getOwnedElement().isEmpty()) {
                        return false;
                    }
                    // 情况 2: 存在且为空，返回该 Package 对象
                    return pkg;
                }
            }
        }
        // 情况 3: 循环结束未找到匹配的 Package，返回 true
        return true;
    }

    private void processInterface(Project project, ElementsFactory factory, NamedElement interfaceElement, Element parentOwner) {
        SessionManager.getInstance().createSession(project, "Generate Signals from Operations");
        try {
            // 查找或创建目标Package

            // 在父包“触发条件”下生成与 Interface 同名的其他若干子Package，此为子包
            Package newChildPkg = factory.createPackageInstance();
            newChildPkg.setName(getTargetPackageName(interfaceElement));
            newChildPkg.setOwner(parentOwner);

            // 获取 Operation 列表
            Collection<Operation> operations = null;
            if (interfaceElement instanceof Interface) {
                operations = ((Interface) interfaceElement).getOwnedOperation();
            } else if (interfaceElement instanceof com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Class) {
                operations = ((com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Class) interfaceElement).getOwnedOperation();
            }

            if (operations != null) {
                for (Operation op : operations) {
                    // 生成与 Operation 同名的 Signal [1]
                    Signal signal = factory.createSignalInstance();
                    signal.setName(op.getName());
                    signal.setOwner(newChildPkg);

                    // 处理 Parameter 并生成 Signal 中的 Property [1]
                    for (Parameter param : op.getOwnedParameter()) {
                        // 排除返回类型的参数 (Return Parameter)
                        if (param.getDirection() != ParameterDirectionKindEnum.RETURN) {
                            Property signalProp = factory.createPropertyInstance();
                            signalProp.setName(param.getName());
                            // 保持 Property 的 Type 与 Parameter 的 Type 一致
                            signalProp.setType(param.getType());
                            signalProp.setOwner(signal);

                            // 设置Signal的Property的可见性为 Public
                            signalProp.setVisibility(VisibilityKindEnum.PUBLIC);
                        }
                    }
                }
            }
            SessionManager.getInstance().closeSession(project);
        } catch (Exception e) {
            SessionManager.getInstance().cancelSession(project);
            e.printStackTrace();
        }
    }

        // 判断是否为 Interface 或 SysML InterfaceBlock
    private boolean isInterfaceOrInterfaceBlock(Element element) {
        if (element instanceof Interface) return true;
        if (element instanceof com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Class) {
            return StereotypesHelper.hasStereotype(element, "InterfaceBlock");
        }
        return false;
    }

    /**
     * 在目标 Pkg 中根据接口 Operation 增量更新 Signal
     *
     *
     */
    private void processInterfaceIncrementally(Project project,
                                               ElementsFactory factory,
                                               Package selectedPkg,
                                               Package triggerPkg) {

        // A: 获取选中 Package 中所有的 Interface Block / Interface 名称列表
        Map<String, NamedElement> mapA = selectedPkg.getOwnedElement().stream()
                .filter(this::isInterfaceOrInterfaceBlock)
                .map(e -> (NamedElement) e)
                .collect(Collectors.toMap(this::getTargetPackageName, e -> e, (v1, v2) -> v1)); // 防止重名导致崩溃

        // B: 获取“触发条件”包 (triggerPkg) 下现有的所有子 Package 列表
        Map<String, Package> mapB = triggerPkg.getOwnedElement().stream()
                .filter(e -> e instanceof Package)
                .map(e -> (Package) e)
                .collect(Collectors.toMap(NamedElement::getName, e -> e, (v1, v2) -> v1));

        SessionManager.getInstance().createSession(project, "Incremental Package Update");
        try {
            // --- 逻辑 A：对比 A 列表，处理“新增”和“恢复” ---
            for (String nameA : mapA.keySet()) {
                NamedElement interfaceElement = mapA.get(nameA);

                // 检查 B 中是否存在同名包或带标记的包
                Package existingSubPkg = mapB.get(nameA);
                //Package markedSubPkg = mapB.get(nameA + TO_BE_DEL_SUFFIX);

                if (existingSubPkg != null) {
                    // A 和 B 中完全同名：不做处理，但通常需要触发内部 Signal 的同步
                    syncSignalsInPackage(interfaceElement, existingSubPkg);
                }
                else {
                    // 情况：A 中有，B 中完全没有 -> 新建 Package
                    Package newSubPkg = factory.createPackageInstance();
                    newSubPkg.setName(nameA);
                    newSubPkg.setOwner(triggerPkg);
                    // 为新包生成 Signal
                    syncSignalsInPackage(interfaceElement, newSubPkg);
                }
            }

            // --- 逻辑 B：对比 B 列表，处理“删除标记” ---
            for (String nameB : mapB.keySet()) {
                // 如果 B 中的包名在 A 列表中找不到 -> 添加后缀
                if (!mapA.containsKey(nameB)) {
                    mapB.get(nameB).dispose(); // 由打标记重命名改为直接删除
                }
            }

            SessionManager.getInstance().closeSession(project);
        } catch (Exception e) {
            SessionManager.getInstance().cancelSession(project);
            e.printStackTrace();
        }

    }

    /**
     * 创建 Signal 及其属性 (Property) [1]
     */
    private void createNewSignal(ElementsFactory factory, Package owner, Operation op) {
        Signal signal = factory.createSignalInstance();
        signal.setName(op.getName());
        signal.setOwner(owner);

        for (Parameter param : op.getOwnedParameter()) {
            if (param.getDirection() != ParameterDirectionKindEnum.RETURN) {
                Property prop = factory.createPropertyInstance();
                prop.setName(param.getName());
                prop.setType(param.getType());
                prop.setVisibility(VisibilityKindEnum.PUBLIC); // 设置为 Public [1]
                prop.setOwner(signal);
            }
        }
    }

    private Collection<Operation> getOperations(NamedElement element) {
        if (element instanceof Interface) return ((Interface) element).getOwnedOperation();
        if (element instanceof Class) return ((Class) element).getOwnedOperation();
        return Collections.emptyList();
    }

    /**
     * 辅助函数：在具体的子包下，同步接口的 Operation 到 Signal
     * @param interfaceElement 来源接口或接口块
     * @param interfacePkg 目标子包
     */
    private void syncSignalsInPackage(NamedElement interfaceElement, Package interfacePkg) {
        Project project = Application.getInstance().getProject();
        ElementsFactory factory = project.getElementsFactory();

        // 1. 获取当前接口所有的 Operation 名称 (列表 A)
        Collection<Operation> currentOps = getOperations(interfaceElement);
        Set<String> currentOpNames = currentOps.stream()
                .map(NamedElement::getName)
                .collect(Collectors.toSet());

        // 2. 获取目标子包下现有的所有 Signal (列表 B)
        List<Signal> existingSignals = interfacePkg.getOwnedElement().stream()
                .filter(e -> e instanceof Signal)
                .map(e -> (Signal) e)
                .collect(Collectors.toList());

        Map<String, Signal> signalMapB = existingSignals.stream()
                .collect(Collectors.toMap(NamedElement::getName, s -> s, (v1, v2) -> v1));

        // --- 增量同步逻辑 ---
        // A: 处理新增或恢复
        for (Operation op : currentOps) {
            String opName = op.getName();
            Signal existingSignal = signalMapB.get(opName); // 直接查找同名信号

            if (existingSignal == null) {
                createNewSignal(factory, interfacePkg, op);
            } else {
                syncPropertiesInSignal(op, existingSignal);
            }
        }

        // B: 处理标记删除
        for (Signal signal : existingSignals) {
            if (!currentOpNames.contains(signal.getName())) {
                signal.dispose(); // 【修改】：直接物理删除
            }
        }
    }

    /**
     * 同步 Signal 中的 Property，使其与 Operation 的 Parameter 保持一致
     */
    private void syncPropertiesInSignal(Operation op, Signal signal) {
        Project project = Application.getInstance().getProject();
        ElementsFactory factory = project.getElementsFactory();

        // 1. 获取 Operation 的有效参数列表 (排除返回参数)
        List<Parameter> currentParams = op.getOwnedParameter().stream()
                .filter(p -> p.getDirection() != ParameterDirectionKindEnum.RETURN)
                .collect(Collectors.toList());
        Map<String, Parameter> paramMap = currentParams.stream()
                .collect(Collectors.toMap(NamedElement::getName, p -> p, (v1, v2) -> v1));

        // 2. 获取 Signal 当前已有的属性列表
        List<Property> existingProps = signal.getOwnedAttribute().stream()
                .filter(e -> e instanceof Property)
                .map(e -> (Property) e)
                .collect(Collectors.toList());

        Map<String, Property> propMapB = existingProps.stream()
                .collect(Collectors.toMap(NamedElement::getName, p -> p, (v1, v2) -> v1));
        // --- 增量同步逻辑 ---

        // A: 处理新增、更新或恢复属性
        for (Parameter param : currentParams) {
            String pName = param.getName();
            Property existingProp = propMapB.get(pName); // 【修改】：直接查找同名属性

            if (existingProp == null) {
                // 完全不存在：新建属性
                Property newProp = factory.createPropertyInstance();
                newProp.setName(pName);
                newProp.setType(param.getType());
                newProp.setVisibility(VisibilityKindEnum.PUBLIC); // 设为 Public
                newProp.setOwner(signal);
            } else {
                // 已存在：恢复名称并同步类型
                existingProp.setType(param.getType()); // 确保类型一致
                existingProp.setVisibility(VisibilityKindEnum.PUBLIC);
            }
        }

        // B: 处理标记删除 (参数中已不存在的属性)
        for (Property prop : existingProps) {
            if (!paramMap.containsKey(prop.getName())) {
                prop.dispose(); // 【修改】：直接物理删除
            }
        }
    }

    /**
     * 辅助方法：获取接口处理后的 Package 名称（若名称以 "_IF" 结尾则去除该后缀）
     */
    private String getTargetPackageName(NamedElement interfaceElement) {
        String name = interfaceElement.getName();
        if (name != null && name.endsWith("_IF")) {
            return name.substring(0, name.length() - 3);
        }
        return name;
    }
}
