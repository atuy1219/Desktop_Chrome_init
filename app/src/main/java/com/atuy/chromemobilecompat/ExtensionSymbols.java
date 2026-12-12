package com.atuy.chromemobilecompat;

final class ExtensionSymbols {
    final String toolbarManagerClassName;
    final String initializeMethodName;
    final String[] initializeParameterDescriptors;
    final String extensionSupplierClassName;
    final String supplierToolbarTabletClassName;
    final String toolbarFieldName;
    final String coordinatorFieldName;
    final String coordinatorClassName;
    final String toolbarManagerGetterOwnerClassName;
    final String toolbarManagerGetterMethodName;
    final String taskInitializerOwnerClassName;
    final String taskInitializerMethodName;
    final String[] taskInitializerParameterDescriptors;
    final String menuHandlerMethodName;
    final String menuHandlerFourthParameterDescriptor;

    ExtensionSymbols(
            String toolbarManagerClassName,
            String initializeMethodName,
            String[] initializeParameterDescriptors,
            String extensionSupplierClassName,
            String supplierToolbarTabletClassName,
            String toolbarFieldName,
            String coordinatorFieldName,
            String coordinatorClassName,
            String toolbarManagerGetterOwnerClassName,
            String toolbarManagerGetterMethodName,
            String taskInitializerOwnerClassName,
            String taskInitializerMethodName,
            String[] taskInitializerParameterDescriptors,
            String menuHandlerMethodName,
            String menuHandlerFourthParameterDescriptor) {
        this.toolbarManagerClassName = toolbarManagerClassName;
        this.initializeMethodName = initializeMethodName;
        this.initializeParameterDescriptors = initializeParameterDescriptors;
        this.extensionSupplierClassName = extensionSupplierClassName;
        this.supplierToolbarTabletClassName = supplierToolbarTabletClassName;
        this.toolbarFieldName = toolbarFieldName;
        this.coordinatorFieldName = coordinatorFieldName;
        this.coordinatorClassName = coordinatorClassName;
        this.toolbarManagerGetterOwnerClassName =
                toolbarManagerGetterOwnerClassName;
        this.toolbarManagerGetterMethodName =
                toolbarManagerGetterMethodName;
        this.taskInitializerOwnerClassName =
                taskInitializerOwnerClassName;
        this.taskInitializerMethodName =
                taskInitializerMethodName;
        this.taskInitializerParameterDescriptors =
                taskInitializerParameterDescriptors;
        this.menuHandlerMethodName = menuHandlerMethodName;
        this.menuHandlerFourthParameterDescriptor =
                menuHandlerFourthParameterDescriptor;
    }

    String describe() {
        return "ToolbarManager=" + toolbarManagerClassName
                + "." + initializeMethodName
                + " supplier=" + extensionSupplierClassName
                + " coordinator=" + coordinatorClassName
                + "/" + coordinatorFieldName
                + " getter=" + toolbarManagerGetterOwnerClassName
                + "." + toolbarManagerGetterMethodName
                + " taskInit=" + taskInitializerOwnerClassName
                + "." + taskInitializerMethodName
                + " menu=" + menuHandlerMethodName
                + " tabletCast=" + supplierToolbarTabletClassName;
    }
}
