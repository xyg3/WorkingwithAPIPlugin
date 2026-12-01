package com.nomagic.training.apis.actions;

import com.nomagic.magicdraw.actions.ActionsGroups;
import com.nomagic.magicdraw.actions.MDAction;
import com.nomagic.magicdraw.core.Application;
import com.nomagic.magicdraw.core.Project;
import com.nomagic.magicdraw.openapi.uml.SessionManager;
import com.nomagic.magicdraw.ui.browser.Browser;
import com.nomagic.magicdraw.ui.browser.Node;
import com.nomagic.magicdraw.ui.browser.Tree;
import com.nomagic.uml2.ext.jmi.helpers.StereotypesHelper;
import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Class;

import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Element;
import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Operation;
import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Package;
import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Parameter;
import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.ParameterDirectionKindEnum;
import com.nomagic.uml2.ext.magicdraw.classes.mdkernel.Type;
import com.nomagic.uml2.ext.magicdraw.mdprofiles.Stereotype;
import com.nomagic.uml2.impl.ElementsFactory;

import javax.annotation.CheckForNull;
import javax.swing.*;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreeCellRenderer;
import javax.swing.tree.TreePath;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import java.util.Objects; // 【新增】：用于替换 requireNonNullElse 表达式

public class ImportIFDefAction extends MDAction {

    // 存储解析出的 API 函数详细原型信息 (API Name -> ApiDetail)
    private final Map<String, ApiDetail> apiDetailMap = new HashMap<>();

    public ImportIFDefAction(@CheckForNull String id, @CheckForNull String name) {
        super(id, name, null, ActionsGroups.ANY_PROJECT_OPENED_RELATED);
    }

    @Override
    public void updateState() {
        setEnabled(Application.getInstance().getProject() != null);
    }

    @Override
    public void actionPerformed(@CheckForNull ActionEvent actionEvent) {

        // 在点击菜单的第一时间进行 Package 选中检查
        Project project = Application.getInstance().getProject();
        Package selectedPackage = getSelectedPackage(project);

        if (selectedPackage == null) {
            JOptionPane.showMessageDialog(Application.getInstance().getMainFrame(),
                    "请先在 Containment Tree (模型树) 中选中任意一个 Package 作为导入的目标位置！",
                    "提示", JOptionPane.WARNING_MESSAGE);
            return; // 拦截后续操作，不再打开文件选择器
        }

        // 校验通过后，再弹出 Windows 文件选择器
        JFileChooser fileChooser = new JFileChooser();
        fileChooser.setDialogTitle("选择接口声明文件");
        fileChooser.setFileFilter(new FileNameExtensionFilter("文本文件 (*.txt)", "txt"));

        int userSelection = fileChooser.showOpenDialog(Application.getInstance().getMainFrame());
        if (userSelection == JFileChooser.APPROVE_OPTION) {
            File selectedFile = fileChooser.getSelectedFile();

            apiDetailMap.clear();
            CheckNode rootNode = parseHeadingHierarchy(selectedFile);
            // 【优化】：移除永远为 false 的 'rootNode == null' 校验
            if (rootNode.getChildCount() == 0) {
                JOptionPane.showMessageDialog(Application.getInstance().getMainFrame(),
                        "未在文件中识别到有效的目录结构！", "提示", JOptionPane.INFORMATION_MESSAGE);
                return;
            }

            showSelectionDialog(selectedFile.getName(), rootNode);
        }
    }

    /**
     * 解析文本文件中的目录层级与 API 函数原型细节
     */
    private CheckNode parseHeadingHierarchy(File file) {
        CheckNode root = new CheckNode(file.getName());

        Pattern level1Pattern = Pattern.compile("^(\\d+)\\s+(.+)");
        Pattern level2Pattern = Pattern.compile("^(\\d+\\.\\d+)\\s+(.+)");
        Pattern level3Pattern = Pattern.compile("^(\\d+\\.\\d+\\.\\d+)\\s+(.+)");

        // 匹配函数原型语法，如: BCM_ReturnCode adjustPosition(uint8 position)
        Pattern protoPattern = Pattern.compile("^([A-Za-z0-9_]+)\\s+([A-Za-z0-9_]+)\\s*\\((.*?)\\)");
        // 匹配表格中的 API 定义，如: #TR|1 BCM_ReturnCode|2 adjustPosition(uint8 position)|3 描述
        Pattern tableProtoPattern = Pattern.compile("#TR\\|1\\s*([A-Za-z0-9_]+)\\s*\\|2\\s*([A-Za-z0-9_]+)\\s*\\((.*?)\\)");

        // 匹配目录行特征（带有两个及以上连续点号 .....）
        Pattern dotsPattern = Pattern.compile("\\.{2,}");
        CheckNode currentLevel1 = null;
        CheckNode currentLevel2 = null;
        boolean skipLevel1 = false; // 用于标记并跳过“前言”和“概述”一级章节
        boolean skipLevel2 = false; // 用于标记并跳过“数据类型定义”章节

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("\uFEFF")) line = line.substring(1); // 过滤 UTF-8 BOM

                // 尝试提取 API 函数原型
                parseApiPrototype(line, protoPattern, tableProtoPattern);

                //【核心过滤逻辑】：仅处理第一部分带有 "......" 的目录行
                if (!dotsPattern.matcher(line).find()) {
                    continue; // 忽略第二部分正文内容，防止污染目录树结构
                }

                // 清理行尾的页码点号（如: "3.1.1 unlock ............................ 27" -> "3.1.1 unlock"）
                String cleanLine = line.replaceAll("\\s*\\.{2,}.*$", "").trim();
                if (cleanLine.isEmpty()) continue;

                Matcher m3 = level3Pattern.matcher(cleanLine);
                Matcher m2 = level2Pattern.matcher(cleanLine);
                Matcher m1 = level1Pattern.matcher(cleanLine);

                if (m3.find()) {
                    // 未处于跳过状态且不包含“数据类型定义”时才加入树形节点
                    // 【新增校验 !skipLevel1】：处于一级或二级跳过状态时均不添加到树节点
                    if (!skipLevel1 && !skipLevel2 && currentLevel2 != null && !cleanLine.contains("数据类型定义")) {
                        if (!containsChild(currentLevel2, cleanLine)) {
                            currentLevel2.add(new CheckNode(cleanLine));
                        }
                    }
                } else if (m2.find()) {
                    // 检测到二级目录为“数据类型定义”时开启跳过标志
                    // 【新增校验 !skipLevel1】：若当前一级目录已被跳过，则直接跳过其子二级目录
                    if (!skipLevel1) {
                        if (cleanLine.contains("数据类型定义")) {
                            skipLevel2 = true;
                            currentLevel2 = null; // 清空当前二级节点，阻断后续三级子项挂载
                        } else {
                            skipLevel2 = false;
                            if (currentLevel1 != null) {
                                currentLevel2 = findOrAddChild(currentLevel1, cleanLine);
                            } else {
                                currentLevel2 = findOrAddChild(root, cleanLine);
                            }
                        }
                    }
                } else if (m1.find()) {
                    // 判断一级标题是否为“前言”或“概述”
                    if (cleanLine.contains("前言") || cleanLine.contains("概述")) {
                        skipLevel1 = true;
                        currentLevel1 = null;
                        currentLevel2 = null;
                    } else {
                        skipLevel1 = false;
                        skipLevel2 = false;
                        currentLevel1 = findOrAddChild(root, cleanLine);
                        currentLevel2 = null;
                    }
                }
            }
        } catch (IOException e) {
            Application.getInstance().getGUILog().log("读取接口声明文件失败: " + e.getMessage());
        }

        return root;
    }

    /**
     * 解析文本中出现的函数原型并存入 map
     */
    private void parseApiPrototype(String line, Pattern protoPattern, Pattern tableProtoPattern) {
        Matcher mTable = tableProtoPattern.matcher(line);
        Matcher mProto = protoPattern.matcher(line);

        if (mTable.find()) {
            recordApiDetail(mTable.group(1), mTable.group(2), mTable.group(3));
        } else if (mProto.find()) {
            String retType = mProto.group(1);
            String apiName = mProto.group(2);
            // 排除系统关键字行
            if (!"typedef".equalsIgnoreCase(retType) && !"struct".equalsIgnoreCase(retType) && !"enum".equalsIgnoreCase(retType)) {
                recordApiDetail(retType, apiName, mProto.group(3));
            }
        }
    }

    private void recordApiDetail(String returnType, String apiName, String paramsStr) {
        if (apiName == null || apiName.isEmpty()) return;
        ApiDetail detail = new ApiDetail();
        detail.apiName = apiName.trim();
        detail.returnType = returnType != null ? returnType.trim() : "void";

        if (paramsStr != null && !paramsStr.trim().isEmpty() && !"无".equals(paramsStr.trim()) && !"void".equalsIgnoreCase(paramsStr.trim())) {
            String[] paramPairs = paramsStr.split(",");
            for (String pair : paramPairs) {
                pair = pair.trim();
                if (pair.isEmpty()) continue;
                String[] parts = pair.split("\\s+");
                if (parts.length >= 2) {
                    ParamDetail pd = new ParamDetail();
                    pd.type = parts[0].trim();
                    pd.name = parts[1].trim();
                    detail.params.add(pd);
                }
            }
        }
        apiDetailMap.put(detail.apiName, detail);
    }

    private CheckNode findOrAddChild(CheckNode parent, String text) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            CheckNode child = (CheckNode) parent.getChildAt(i);
            if (text.equals(child.getUserObject().toString())) {
                return child;
            }
        }
        CheckNode newChild = new CheckNode(text);
        parent.add(newChild);
        return newChild;
    }

    private boolean containsChild(CheckNode parent, String childName) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            CheckNode child = (CheckNode) parent.getChildAt(i);
            if (childName.equals(child.getUserObject().toString())) {
                return true;
            }
        }
        return false;
    }

    private void showSelectionDialog(String fileName, CheckNode rootNode) {
        Frame mainFrame = Application.getInstance().getMainFrame();
        JDialog dialog = new JDialog(mainFrame, "选择导入的接口内容 - " + fileName, true);
        dialog.setLayout(new BorderLayout());
        dialog.setSize(550, 600);
        dialog.setLocationRelativeTo(mainFrame);

        JPanel topPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        JCheckBox selectAllCheckBox = new JCheckBox("全选", true);
        topPanel.add(selectAllCheckBox);
        dialog.add(topPanel, BorderLayout.NORTH);

        JTree tree = new JTree(new DefaultTreeModel(rootNode));
        tree.setCellRenderer(new CheckRenderer());
        tree.setRowHeight(24);

        selectAllCheckBox.addActionListener(e -> {
            boolean selected = selectAllCheckBox.isSelected();
            rootNode.setSelected(selected);
            setChildrenSelected(rootNode, selected);
            tree.repaint();
        });

        tree.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                int row = tree.getRowForLocation(e.getX(), e.getY());
                TreePath path = tree.getPathForRow(row);
                if (path != null) {
                    CheckNode node = (CheckNode) path.getLastPathComponent();
                    boolean newState = !node.isSelected();
                    node.setSelected(newState);
                    setChildrenSelected(node, newState);

                    selectAllCheckBox.setSelected(areAllNodesSelected(rootNode));
                    tree.repaint();
                }
            }
        });

        JScrollPane scrollPane = new JScrollPane(tree);
        dialog.add(scrollPane, BorderLayout.CENTER);

        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JButton btnOk = new JButton("确认导入");
        JButton btnCancel = new JButton("取消");

        btnOk.addActionListener(e -> {
            Project project = Application.getInstance().getProject();
            Package selectedPackage = getSelectedPackage(project);

            // 由于JFileChooser以及模态对话框JDialog都会阻塞父窗口的交互，用户在弹窗开启期间确实无法在Magic主界面进行任何操作
            /*
            if (selectedPackage == null) {
                JOptionPane.showMessageDialog(dialog,
                        "请先在 Containment Tree (模型树) 中选中任意一个 Package 作为导入的目标位置！",
                        "提示", JOptionPane.WARNING_MESSAGE);
                return;
            }
            */
            dialog.dispose();
            importSelectedInterfaces(project, selectedPackage, rootNode);
        });

        btnCancel.addActionListener(e -> dialog.dispose());

        buttonPanel.add(btnOk);
        buttonPanel.add(btnCancel);
        dialog.add(buttonPanel, BorderLayout.SOUTH);

        dialog.setVisible(true);
    }

    private Package getSelectedPackage(Project project) {
        if (project == null) return null;

        Browser browser = Application.getInstance().getMainFrame().getBrowser();
        if (browser != null) {
            Tree tree = browser.getContainmentTree();
            if (tree != null && tree.getSelectedNodes() != null) {
                for (Node node : tree.getSelectedNodes()) {
                    if (node != null && node.getUserObject() instanceof Package) {
                        return (Package) node.getUserObject();
                    }
                }
            }

            Tree activeTree = browser.getActiveTree();
            if (activeTree != null && activeTree.getSelectedNodes() != null) {
                for (Node node : activeTree.getSelectedNodes()) {
                    if (node != null && node.getUserObject() instanceof Package) {
                        return (Package) node.getUserObject();
                    }
                }
            }
        }
        return null;
    }

    /**
     * 导入 InterfaceBlock 及其对应的 Operation 和 Parameter
     */
    private void importSelectedInterfaces(Project project, Package selectedPackage, CheckNode rootNode) {
        List<CheckNode> selectedLevel3Nodes = new ArrayList<>();
        collectSelectedLevel3Nodes(rootNode, selectedLevel3Nodes);

        if (selectedLevel3Nodes.isEmpty()) {
            JOptionPane.showMessageDialog(null, "未勾选任何需要导入的接口！", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        ElementsFactory factory = project.getElementsFactory();

        SessionManager.getInstance().createSession(project, "Import Interface Declarations and Operations");
        try {
            Stereotype ibStereotype = StereotypesHelper.getStereotype(project, "InterfaceBlock");
            int count = 0;

            for (CheckNode node3 : selectedLevel3Nodes) {
                CheckNode node2 = (CheckNode) node3.getParent();
                CheckNode node1 = (node2 != null) ? (CheckNode) node2.getParent() : null;

                if (node1 == null) continue;

                String level1Name = node1.getUserObject().toString();
                String level2Name = node2.getUserObject().toString();
                String level3Text = node3.getUserObject().toString();

                // 1. 生成或查找各层级 Package
                Package pkgLevel1 = findOrCreatePackage(factory, selectedPackage, level1Name);
                Package pkgLevel2 = findOrCreatePackage(factory, pkgLevel1, level2Name);
                Package ifDeclPackage = findOrCreatePackage(factory, pkgLevel2, "接口声明");

                // 2. 生成 InterfaceBlock
                String apiName = extractApiName(level3Text);
                String interfaceBlockName = apiName + "_IF";
                Class interfaceBlockClass = createInterfaceBlock(project, factory, ifDeclPackage, interfaceBlockName, ibStereotype);

                // 3. 为 InterfaceBlock 自动填充 Operation 及其 Parameter
                ApiDetail detail = apiDetailMap.get(apiName);
                if (detail == null) {
                    // 补全默认 Operation（若未匹配到复杂原型）
                    detail = new ApiDetail();
                    detail.apiName = apiName;
                    detail.returnType = "void";
                }
                syncOperationAndParameters(project, factory, interfaceBlockClass, detail, ifDeclPackage);

                count++;
            }

            SessionManager.getInstance().closeSession(project);
            Application.getInstance().getGUILog().log("成功导入 " + count + " 个 InterfaceBlock 及其 Operation/Parameter。");
            JOptionPane.showMessageDialog(null, "成功导入 " + count + " 个 InterfaceBlock 及其 Operation 和 Parameter！", "完成", JOptionPane.INFORMATION_MESSAGE);

        } catch (Exception e) {
            SessionManager.getInstance().cancelSession(project);
            Application.getInstance().getGUILog().log("导入接口声明及 Operation 失败: " + e.getMessage());
            //e.printStackTrace();
        }
    }

    /**
     * 为 InterfaceBlock 同步 Operation 及 Parameter (包含 ParameterDirectionKindEnum 及其数据类型)
     */
    private void syncOperationAndParameters(Project project, ElementsFactory factory, Class interfaceBlockClass, ApiDetail detail, Package defaultPkg) {
        if (detail == null || detail.apiName == null || detail.apiName.isEmpty()) return;

        // 1. 查找或创建 Operation
        Operation op = null;
        for (Element child : interfaceBlockClass.getOwnedElement()) {
            if (child instanceof Operation && detail.apiName.equals(((Operation) child).getName())) {
                op = (Operation) child;
                break;
            }
        }
        if (op == null) {
            op = factory.createOperationInstance();
            op.setName(detail.apiName);
            op.setOwner(interfaceBlockClass);
        }

        // 刷新已有的 Parameter
        List<Parameter> existingParams = new ArrayList<>(op.getOwnedParameter());
        for (Parameter p : existingParams) {
            p.dispose();
        }

        // ------------------ 【新增】：获取 SysML Integer 类型 ------------------
        Type sysmlIntegerType = findSysMLIntegerType(project);

        // 2. 处理输入参数 (ParameterDirectionKindEnum.IN)
        for (ParamDetail pd : detail.params) {
            Parameter param = factory.createParameterInstance();
            param.setName(pd.name);
            param.setDirection(ParameterDirectionKindEnum.IN);
            param.setOwner(op);

            // 【修改点】：仅在入参类型为 uint8/unit8 时绑定 Integer(SysML)，其它类型保持为空
            if (pd.type != null) {
                String normalizedType = pd.type.trim().toLowerCase();
                if ("uint8".equals(normalizedType) || "unit8".equals(normalizedType)) {
                    if (sysmlIntegerType != null) {
                        param.setType(sysmlIntegerType);
                    }
                }
            }
        }

        // 3. 处理返回值参数 (ParameterDirectionKindEnum.RETURN)
        if (detail.returnType != null && !"void".equalsIgnoreCase(detail.returnType.trim())) {
            Parameter retParam = factory.createParameterInstance();
            retParam.setName("return");
            retParam.setDirection(ParameterDirectionKindEnum.RETURN);
            retParam.setOwner(op);
            // 【修改点】：有返回值时创建方向为 return 的参数，暂不调用 setType()
        }
    }

    /**
     * 从自动引用的 Sys ML Profile.mdzip 工程中，精准获取路径为: Libraries -> PrimitiveValueTypes -> Integer 的 SysML 元素
     */
    private Type findSysMLIntegerType(Project project) {
        if (project == null || project.getModels() == null) return null;

        // 遍历项目根模型及关联引用的 Sys ML Profile 工程
        for (Package modelPkg : project.getModels()) {
            Type targetType = searchSysMLInteger(modelPkg);
            if (targetType != null) {
                return targetType;
            }
        }
        return null;
    }

    /**
     * 递归搜索名称为 Integer 且符合 Libraries -> PrimitiveValueTypes 包路径的 SysML 节点
     */
    private Type searchSysMLInteger(Package pkg) {
        if (pkg == null) return null;

        for (Element child : pkg.getOwnedElement()) {
            if (child instanceof Type && "Integer".equals(((Type) child).getName())) {
                Type type = (Type) child;
                if (isInsideLibrariesPrimitiveValueTypes(type)) {
                    return type;
                }
            }
            if (child instanceof Package) {
                Type found = searchSysMLInteger((Package) child);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * 校验 Type 节点是否位于 Libraries -> PrimitiveValueTypes 包路径下
     */
    private boolean isInsideLibrariesPrimitiveValueTypes(Type type) {
        Element parent = type.getOwner();
        if (parent instanceof Package) {
            Package pVT = (Package) parent;
            // 校验第一层父包是否为 PrimitiveValueTypes
            if ("PrimitiveValueTypes".equalsIgnoreCase(pVT.getName())) {
                Element grandParent = pVT.getOwner();
                if (grandParent instanceof Package) {
                    Package libPkg = (Package) grandParent;
                    // 校验第二层祖父包是否为 Libraries
                    if ("Libraries".equalsIgnoreCase(libPkg.getName())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private String extractApiName(String level3Text) {
        if (level3Text == null) return "";
        String name = level3Text.replaceFirst("^\\d+(\\.\\d+)*\\s*", "").trim();
        int pIdx = name.indexOf('(');
        if (pIdx > 0) {
            name = name.substring(0, pIdx).trim();
        }
        return name;
    }

    private Package findOrCreatePackage(ElementsFactory factory, Element owner, String name) {
        for (Element child : owner.getOwnedElement()) {
            if (child instanceof Package) {
                Package pkg = (Package) child;
                if (name.equals(pkg.getName())) {
                    return pkg;
                }
            }
        }
        Package newPkg = factory.createPackageInstance();
        newPkg.setName(name);
        newPkg.setOwner(owner);
        return newPkg;
    }

    private Class createInterfaceBlock(Project project, ElementsFactory factory, Package ownerPkg, String name, Stereotype ibStereotype) {
        for (Element child : ownerPkg.getOwnedElement()) {
            if (child instanceof Class) {
                Class c = (Class) child;
                if (name.equals(c.getName())) {
                    if (ibStereotype != null && !StereotypesHelper.hasStereotype(c, ibStereotype)) {
                        StereotypesHelper.addStereotype(c, ibStereotype);
                    }
                    return c;
                }
            }
        }

        Class ibClass = factory.createClassInstance();
        ibClass.setName(name);
        ibClass.setOwner(ownerPkg);

        if (ibStereotype != null) {
            StereotypesHelper.addStereotype(ibClass, ibStereotype);
        }
        return ibClass;
    }

    private void collectSelectedLevel3Nodes(CheckNode node, List<CheckNode> list) {
        if (node.isSelected() && node.getChildCount() == 0 && !node.isRoot()) {
            list.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            collectSelectedLevel3Nodes((CheckNode) node.getChildAt(i), list);
        }
    }

    private boolean areAllNodesSelected(CheckNode node) {
        if (!node.isSelected()) return false;
        for (int i = 0; i < node.getChildCount(); i++) {
            if (!areAllNodesSelected((CheckNode) node.getChildAt(i))) {
                return false;
            }
        }
        return true;
    }

    private void setChildrenSelected(CheckNode parent, boolean selected) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            CheckNode child = (CheckNode) parent.getChildAt(i);
            child.setSelected(selected);
            setChildrenSelected(child, selected);
        }
    }

    // --- 辅助数据结构 ---
    static class ApiDetail {
        String apiName;
        String returnType;
        List<ParamDetail> params = new ArrayList<>();
    }

    static class ParamDetail {
        String type;
        String name;
    }

    static class CheckNode extends DefaultMutableTreeNode {
        private boolean isSelected = true;

        public CheckNode(Object userObject) {
            super(userObject);
        }

        public boolean isSelected() { return isSelected; }
        public void setSelected(boolean selected) { this.isSelected = selected; }
    }

    static class CheckRenderer extends JPanel implements TreeCellRenderer {
        private final JCheckBox checkBox = new JCheckBox();
        private final JLabel label = new JLabel();

        public CheckRenderer() {
            setLayout(new BorderLayout());
            add(checkBox, BorderLayout.WEST);
            add(label, BorderLayout.CENTER);
            checkBox.setOpaque(false);
            setOpaque(false);
        }

        @Override
        public Component getTreeCellRendererComponent(JTree tree, Object value, boolean selected,
                                                      boolean expanded, boolean leaf, int row, boolean hasFocus) {
            // 【优化 15】：使用模式匹配变量 node (消除 Warning 612)
            if (value instanceof CheckNode node) {
                //CheckNode node = (CheckNode) value;
                checkBox.setSelected(node.isSelected());
                label.setText(node.getUserObject().toString());
            } else {
                //label.setText(value != null ? value.toString() : "");
                // 【优化 3】：使用 Objects.requireNonNullElse (消除 Warning 137)
                label.setText(Objects.requireNonNullElse(value, "").toString());
            }
            return this;
        }
    }
}