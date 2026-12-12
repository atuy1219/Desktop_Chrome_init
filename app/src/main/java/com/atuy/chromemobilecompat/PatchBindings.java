package com.atuy.chromemobilecompat;

import java.lang.reflect.Method;
import java.util.Map;
import org.luckypray.dexkit.wrap.DexMethod;

/** Adapt discovered descriptors to the existing Chrome-side UI/repair callbacks. */
final class PatchBindings {
    static Method menu(PatchRuntime run, Map<String,String> hits) throws Exception {
        Method m = run.method(hits, "menu", false);
        var p = m.getParameterTypes();
        if (m.getReturnType() != boolean.class || p.length != 4 || p[0] != int.class
                || p[1] != boolean.class || p[2] != android.os.Bundle.class || p[3].isPrimitive()) {
            throw new NoSuchMethodException("menu signature");
        }
        return m;
    }

    static ExtensionSymbols extensions(PatchRuntime run, Map<String,String> hits) throws Exception {
        var init = run.method(hits, "initializer", false);
        var factory = run.method(hits, "supplier", false);
        var field = run.field(hits, "coordinator", false);
        var getter = run.method(hits, "managerGetter", false);
        var menu = menu(run, hits);
        var task = hits.containsKey("task") ? run.method(hits, "task", false) : null;
        if (field.getDeclaringClass() != init.getDeclaringClass()
                || getter.getReturnType() != init.getDeclaringClass()
                || !java.util.function.Supplier.class.isAssignableFrom(factory.getDeclaringClass())
                || init.getReturnType() != void.class || factory.getReturnType() != Object.class)
            throw new NoSuchMethodException("Extensions relationships");
        String tablet = hits.get("tablet");
        var toolbarField = run.field(hits, "toolbarField", false);
        if (!PatchFingerprints.TABLET.equals(tablet)
                || toolbarField.getDeclaringClass() != init.getDeclaringClass()
                || !android.view.ViewGroup.class.isAssignableFrom(run.type(tablet))
                || !toolbarField.getType().isAssignableFrom(run.type(tablet))) {
            throw new NoSuchMethodException("Supplier toolbar cast target unavailable");
        }
        var initDesc = new DexMethod(init).toString();
        return new ExtensionSymbols(init.getDeclaringClass().getName(), init.getName(),
                parameters(initDesc), factory.getDeclaringClass().getName(), tablet, toolbarField.getName(), field.getName(),
                field.getType().getName(), getter.getDeclaringClass().getName(), getter.getName(),
                task == null ? null : task.getDeclaringClass().getName(), task == null ? null : task.getName(),
                task == null ? null : parameters(new DexMethod(task).toString()), menu.getName(),
                parameters(new DexMethod(menu).toString())[3]);
    }

    static String[] parameters(String d) {
        var out = new java.util.ArrayList<String>();
        for (int i=d.indexOf('(')+1, end=d.indexOf(')'); i<end;) {
            int start=i;
            while (d.charAt(i)=='[') i++;
            if (d.charAt(i)=='L') i=d.indexOf(';',i)+1;
            else i++;
            if (i<=start || i>end) throw new IllegalArgumentException("Invalid parameter descriptor");
            out.add(d.substring(start,i));
        }
        return out.toArray(new String[0]);
    }
}
