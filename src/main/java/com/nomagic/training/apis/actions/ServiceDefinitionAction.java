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
import com.nomagic.uml2.ext.magicdraw.mdprofiles.Stereotype;
import com.nomagic.uml2.impl.ElementsFactory;

import javax.annotation.CheckForNull;
import javax.swing.*;
import java.awt.event.ActionEvent;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 右键菜单 Action：基于 Interface / InterfaceBlock 自动增量生成“服务定义”包及其内部的 SysML Block 和 Operation
 */
@SuppressWarnings("deprecation")
public class ServiceDefinitionAction extends DefaultBrowserAction {

    public ServiceDefinitionAction(@CheckForNull String id,
                                   @CheckForNull String name) {
        super(id, name, KeyStroke.getKeyStroke("control shift S"), null);
    }

    @Override
    public void actionPerformed(@CheckForNull ActionEvent actionEvent) {
        interfaceToServiceDefinition();
    }

    @Override
    public void updateState() {
        setEnabled(getTree() != null && getTree().getSelectedNode() != null
                && getTree().getSelectedNode().getUserObject() instanceof Package);
    }

    private void interfaceToServiceDefinition() {
        Project project = Application.getInstance().getProject();
        if (project == null) return;

        ElementsFactory factory = project.getElementsFactory();

        final Tree tree = getTree();
        if (tree != null) {
            final Node[] selectedNodes = tree.getSelectedNodes();
            for (Node node : selectedNodes) {
                final Object userObject = node.getUserObject();
                if (userObject instanceof Package sourcePkg) {
                    //Package sourcePkg = (Package) userObject;
                    Element parentOwner = sourcePkg.getOwner();

                    // 检查父容器下“服务定义”Package 的状态
                    Object status = checkServicePackageStatus(parentOwner);
                    Package serviceParentPkg = null;

                    if (status instanceof Boolean) {
                        if ((Boolean) status) {
                            // 情况 1: 不存在，创建同级“服务定义”顶级 Package
                            serviceParentPkg = factory.createPackageInstance();
                            serviceParentPkg.setName("服务定义");
                            serviceParentPkg.setOwner(parentOwner);
                        } else {
                            // 情况 2: 存在且不为空，找到该包并执行增量更新
                            for (Element child : parentOwner.getOwnedElement()) {
                                if (child instanceof Package pkg) {
                                    if ("服务定义".equals(pkg.getName())) {
                                        Collection<Element> ownedElements = pkg.getOwnedElement();
                                        if (ownedElements != null && !ownedElements.isEmpty()) {
                                            serviceParentPkg = pkg;
                                            processInterfaceIncrementally(project, factory, sourcePkg, serviceParentPkg);
                                        }
                                    }
                                }
                            }
                            continue;
                        }
                    } else if (status instanceof Package) {
                        // 情况 3: 存在但为空，直接复用
                        serviceParentPkg = (Package) status;
                        Application.getInstance().getGUILog().log("使用已存在的空‘服务定义’包。");
                    }

                    // 首次创建或向空包填充内容
                    for (Element child : sourcePkg.getOwnedElement()) {
                        if (isInterfaceOrInterfaceBlock(child)) {
                            processInterface(project, factory, (NamedElement) child, serviceParentPkg);
                        }
                    }
                }
            }
        }
    }

    /**
     * 检查“服务定义”Package 状态：
     * - 不存在返回 true
     * - 存在且为空返回对应 Package 对象
     * - 存在且不为空返回 false
     */
    private Object checkServicePackageStatus(Element parentContainer) {
        if (parentContainer == null) {
            return true;
        }

        for (Element child : parentContainer.getOwnedElement()) {
            if (child instanceof Package pkg) {
                //Package pkg = (Package) child;
                if ("服务定义".equals(pkg.getName())) {
                    if (pkg.getOwnedElement() != null && !pkg.getOwnedElement().isEmpty()) {
                        return false;
                    }
                    return pkg;
                }
            }
        }
        return true;
    }

    /**
     * 全新生成：创建子包、SysML Block 以及挂载在其下的 Operation 和 Parameter
     */
    private void processInterface(Project project, ElementsFactory factory, NamedElement interfaceElement, Element parentOwner) {
        SessionManager.getInstance().createSession(project, "Generate Service Definitions from Operations");
        try {
            String pkgName = getTargetPackageName(interfaceElement);

            // 1. 创建目标子 Package（移除 _IF 后缀）
            Package newChildPkg = factory.createPackageInstance();
            newChildPkg.setName(pkgName);
            newChildPkg.setOwner(parentOwner);

            // 2. 在子包内创建同名 Class 并赋予 SysML «Block» 构型
            Class serviceBlock = factory.createClassInstance();
            serviceBlock.setName(pkgName);
            serviceBlock.setOwner(newChildPkg);

            Stereotype blockStereotype = StereotypesHelper.getStereotype(project,"Block");
            if (blockStereotype != null) {
                StereotypesHelper.addStereotype(serviceBlock, blockStereotype);
            }

            // 3. 复制 Operation 及其 Parameter
            Collection<Operation> operations = getOperations(interfaceElement);

            if (operations != null) {
                for (Operation op : operations) {
                    createNewOperation(factory, serviceBlock, op);
                }
            }
            SessionManager.getInstance().closeSession(project);
        } catch (Exception e) {
            SessionManager.getInstance().cancelSession(project);
            //e.printStackTrace();
            Application.getInstance().getGUILog().log("生成服务定义异常: " + e.getMessage());
        }
    }

    private boolean isInterfaceOrInterfaceBlock(Element element) {
        if (element instanceof Interface) return true;
        if (element instanceof Class) {
            return StereotypesHelper.hasStereotype(element, "InterfaceBlock");
        }
        return false;
    }

    /**
     * 提取包名（若接口名称包含 "_IF" 后缀则予以裁剪）
     */
    private String getTargetPackageName(NamedElement interfaceElement) {
        String name = interfaceElement.getName();
        if (name != null && name.endsWith("_IF")) {
            return name.substring(0, name.length() - 3);
        }
        return name;
    }

    private Collection<Operation> getOperations(NamedElement element) {
        if (element instanceof Interface) return ((Interface) element).getOwnedOperation();
        if (element instanceof Class) return ((Class) element).getOwnedOperation();
        return Collections.emptyList();
    }

    /**
     * 增量更新逻辑（包级别）：比对接口与目标包，处理新增、同步与直接物理删除
     */
    private void processInterfaceIncrementally(Project project,
                                               ElementsFactory factory,
                                               Package selectedPkg,
                                               Package servicePkg) {
        Map<String, NamedElement> mapA = selectedPkg.getOwnedElement().stream()
                .filter(this::isInterfaceOrInterfaceBlock)
                .map(e -> (NamedElement) e)
                .collect(Collectors.toMap(this::getTargetPackageName, e -> e, (v1, v2) -> v1));

        Map<String, Package> mapB = servicePkg.getOwnedElement().stream()
                .filter(e -> e instanceof Package)
                .map(e -> (Package) e)
                .collect(Collectors.toMap(NamedElement::getName, e -> e, (v1, v2) -> v1));

        SessionManager.getInstance().createSession(project, "Incremental Service Package Update");
        try {
            // --- 逻辑 A：处理新增与内容同步 ---
            for (String nameA : mapA.keySet()) {
                NamedElement interfaceElement = mapA.get(nameA);
                Package existingSubPkg = mapB.get(nameA);

                if (existingSubPkg != null) {
                    syncOperationsInPackage(interfaceElement, existingSubPkg, nameA);
                } else {
                    Package newSubPkg = factory.createPackageInstance();
                    newSubPkg.setName(nameA);
                    newSubPkg.setOwner(servicePkg);

                    Class newServiceBlock = factory.createClassInstance();
                    newServiceBlock.setName(nameA);
                    newServiceBlock.setOwner(newSubPkg);

                    Stereotype blockStereotype = StereotypesHelper.getStereotype(project, "Block");
                    if (blockStereotype != null) {
                        StereotypesHelper.addStereotype(newServiceBlock, blockStereotype);
                    }

                    syncOperationsInPackage(interfaceElement, newSubPkg, nameA);
                }
            }

            // --- 逻辑 B：处理直接物理删除（对源端已不存在的子包执行 dispose） ---
            for (String nameB : mapB.keySet()) {
                if (!mapA.containsKey(nameB)) {
                    mapB.get(nameB).dispose();
                }
            }

            SessionManager.getInstance().closeSession(project);
        } catch (Exception e) {
            SessionManager.getInstance().cancelSession(project);
            //e.printStackTrace();
            Application.getInstance().getGUILog().log("增量更新服务定义失败: " + e.getMessage());
        }
    }

    /**
     * 同步子包下的宿主 Block 及 Operation 列表
     */
    private void syncOperationsInPackage(NamedElement interfaceElement, Package serviceSubPkg, String serviceName) {
        Project project = Application.getInstance().getProject();
        if (project == null) return;
        ElementsFactory factory = project.getElementsFactory();

        Stereotype blockStereotype = StereotypesHelper.getStereotype(project, "Block");

        // 查找或补全包内同名 Block 宿主
        Class serviceBlock = serviceSubPkg.getOwnedElement().stream()
                .filter(e -> e instanceof Class && serviceName.equals(((Class) e).getName()))
                .map(e -> (Class) e)
                .findFirst()
                .orElseGet(() -> {
                    Class c = factory.createClassInstance();
                    c.setName(serviceName);
                    c.setOwner(serviceSubPkg);
                    if (blockStereotype != null) {
                        StereotypesHelper.addStereotype(c, blockStereotype);
                    }
                    return c;
                });

        // 确保该 Class 包含 «Block» 构型
        if (blockStereotype != null && !StereotypesHelper.hasStereotype(serviceBlock, "Block")) {
            StereotypesHelper.addStereotype(serviceBlock, blockStereotype);
        }

        Collection<Operation> currentOps = getOperations(interfaceElement);
        Set<String> currentOpNames = currentOps.stream()
                .map(NamedElement::getName)
                .collect(Collectors.toSet());

        List<Operation> existingOps = serviceBlock.getOwnedOperation().stream()
                .toList();
                //.collect(Collectors.toList());

        Map<String, Operation> opMapB = existingOps.stream()
                .collect(Collectors.toMap(NamedElement::getName, o -> o, (v1, v2) -> v1));

        // --- 逻辑 A：处理 Operation 新增与参数同步 ---
        for (Operation srcOp : currentOps) {
            String opName = srcOp.getName();
            Operation existingOp = opMapB.get(opName);
            if (existingOp == null) {
                createNewOperation(factory, serviceBlock, srcOp);
            } else {
                syncParametersInOperation(srcOp, existingOp);
            }
        }

        // --- 逻辑 B：处理 Operation 物理删除 ---
        for (Operation targetOp : existingOps) {
            if (!currentOpNames.contains(targetOp.getName())) {
                targetOp.dispose();
            }
        }
    }

    /**
     * 创建新的 Operation 及其 Parameter 属性（名称、类型、方向）
     */
    private void createNewOperation(ElementsFactory factory, Class ownerClass, Operation srcOp) {
        Operation targetOp = factory.createOperationInstance();
        targetOp.setName(srcOp.getName());
        targetOp.setOwner(ownerClass);

        for (Parameter srcParam : srcOp.getOwnedParameter()) {
            Parameter targetParam = factory.createParameterInstance();
            targetParam.setName(srcParam.getName());
            targetParam.setType(srcParam.getType());
            targetParam.setDirection(srcParam.getDirection());
            targetParam.setOwner(targetOp);
        }
    }

    /**
     * 同步 Operation 内部的 Parameter 列表（支持新增、更新类型/方向与物理删除）
     */
    private void syncParametersInOperation(Operation srcOp, Operation targetOp) {
        Project project = Application.getInstance().getProject();
        if (project == null) return;
        ElementsFactory factory = project.getElementsFactory();

        List<Parameter> currentParams = new ArrayList<>(srcOp.getOwnedParameter());
        Map<String, Parameter> paramMapA = currentParams.stream()
                .collect(Collectors.toMap(NamedElement::getName, p -> p, (v1, v2) -> v1));

        List<Parameter> existingParams = new ArrayList<>(targetOp.getOwnedParameter());
        Map<String, Parameter> paramMapB = existingParams.stream()
                .collect(Collectors.toMap(NamedElement::getName, p -> p, (v1, v2) -> v1));

        // --- 逻辑 A：处理参数新增或更新类型与方向 ---
        for (Parameter srcParam : currentParams) {
            String pName = srcParam.getName();
            Parameter existingParam = paramMapB.get(pName);

            if (existingParam == null) {
                Parameter targetParam = factory.createParameterInstance();
                targetParam.setName(pName);
                targetParam.setType(srcParam.getType());
                targetParam.setDirection(srcParam.getDirection());
                targetParam.setOwner(targetOp);
            } else {
                existingParam.setType(srcParam.getType());
                existingParam.setDirection(srcParam.getDirection());
            }
        }

        // --- 逻辑 B：处理多余参数的物理删除 ---
        for (Parameter targetParam : existingParams) {
            if (!paramMapA.containsKey(targetParam.getName())) {
                targetParam.dispose();
            }
        }
    }
}
