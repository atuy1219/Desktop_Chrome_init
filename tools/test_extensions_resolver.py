"""Exercise ChromeDexResolver.resolve with Chromium-shaped synthetic APKs.

Set D8 or JAVAC to override the executables. No retail Chrome APK is used.
"""
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
PKG = "com.atuy.chromemobilecompat"
RESOLVER = ROOT / "app/src/main/java" / Path(*PKG.split(".")) / "ChromeDexResolver.java"
APP_INFO = "android.content.pm.ApplicationInfo"
COORD = "org.chromium.chrome.browser.toolbar.extensions.ExtensionsToolbarCoordinator"
CASES = {
    "renamed": (True, "a.b", "c.show();"),
    "interface_type": (True, COORD, "c.show();"),
    "wrong_receiver": (False, "a.b", "other.show();"),
    "no_marker": (False, "a.b", "c.show();"),
    "ambiguous": (False, "a.b", "c.show(); m.second().show();"),
    "no_initializer_write": (False, "a.b", "c.show();"),
}


def run(*args):
    subprocess.run(args, check=True)


def write(base, fqcn, body):
    package, simple = fqcn.rsplit(".", 1)
    f = base / Path(*package.split(".")) / (simple + ".java")
    f.parent.mkdir(parents=True, exist_ok=True)
    f.write_text(f"package {package};\n" + body, encoding="utf-8")
    return f


def fixture(base, case, co, call):
    src = base / "src"
    name = co.rsplit(".", 1)[1]
    for cls in ("android.os.Bundle", "android.view.ViewStub",
                "android.view.View", "org.chromium.ui.base.WindowAndroid",
                "org.chromium.chrome.browser.toolbar.top.ToolbarControlContainer",
                "org.chromium.chrome.browser.toolbar.LocationBarModel",
                "org.chromium.chrome.browser.profiles.Profile"):
        name_i = cls.rsplit(".", 1)[1]
        extra = "public interface OnClickListener {}" if name_i == "View" else ""
        write(src, cls, f"public class {name_i} {{ {extra} }}")
    write(src, co, f"public interface {name} {{ void show(); }}")
    write(src, "a.Manager", f"""
public class Manager {{
    org.chromium.chrome.browser.toolbar.top.ToolbarControlContainer t;
    org.chromium.ui.base.WindowAndroid w;
    org.chromium.chrome.browser.toolbar.LocationBarModel location;
    {co} field, duplicate;
    public {co} first() {{ return field; }}
    public {co} second() {{ return duplicate; }}
    public void init(int a, int b, Runnable r, android.view.View.OnClickListener k,
                     int c, int d, int e, int f, int g) {{
        java.util.function.Supplier<Object> s = new Capture(
                this, new android.view.ViewStub(),
                new org.chromium.chrome.browser.profiles.Profile(), r);
        {'s.get();' if case == 'no_initializer_write' else f'field = ({co})s.get();'}
        {'duplicate = field;' if case == 'ambiguous' else ''}
    }}
    static class Capture implements java.util.function.Supplier<Object> {{
        Manager m; android.view.ViewStub v;
        org.chromium.chrome.browser.profiles.Profile p; Runnable r;
        Capture(Manager m, android.view.ViewStub v,
                org.chromium.chrome.browser.profiles.Profile p, Runnable r) {{
            this.m = m; this.v = v; this.p = p; this.r = r;
        }}
        public Object get() {{ return null; }}
    }}
}}
""")
    marker = "MobileMenuExtensionsMenu" if case != "no_marker" else "AnotherMenu"
    write(src, "org.chromium.chrome.browser.ChromeTabbedActivity", f"""
public class ChromeTabbedActivity {{
    a.Manager m;
    {co} other;
    public boolean command(int x, boolean b, android.os.Bundle u, Object o) {{
        {co} c = m.first();
        {call}
        System.out.println("{marker}");
        return true;
    }}
}}
""")
    classes = base / "classes"
    classes.mkdir()
    run(os.environ.get("JAVAC", "javac"), "--release", "8", "-d", classes,
        *src.rglob("*.java"))
    jar = base / "fixture.jar"
    with ZipFile(jar, "w") as z:
        for cls in classes.rglob("*.class"):
            z.write(cls, cls.relative_to(classes))
    apk = base / "fixture.zip"
    run(os.environ.get("D8", "d8"), "--release", "--min-api", "29",
        "--output", apk, jar)
    return apk


def main():
    with TemporaryDirectory() as tmp:
        tmp = Path(tmp)
        stub = write(tmp, APP_INFO,
                     "public class ApplicationInfo { public String sourceDir; "
                     "public String[] splitSourceDirs; }")
        runner = write(tmp, PKG + ".Check", """
public class Check {
    public static void main(String[] args) throws Exception {
        android.content.pm.ApplicationInfo info = new android.content.pm.ApplicationInfo();
        info.sourceDir = args[0];
        try {
            ChromeDexResolver.Symbols s = ChromeDexResolver.resolve(info);
            if (!args[1].equals("true") || !"field".equals(s.coordinatorFieldName)
                    || !"command".equals(s.menuHandlerMethodName)
                    || !args[2].equals(s.coordinatorClassName)) {
                throw new AssertionError(s.describe());
            }
        } catch (java.io.IOException e) {
            if (!args[1].equals("false")
                    || (!e.getMessage().startsWith("Could not structurally resolve Extensions coordinator")
                        && !e.getMessage().startsWith("Ambiguous source-linked Extensions coordinator"))) {
                throw e;
            }
        }
    }
}
""")
        classes = tmp / "runner"
        classes.mkdir()
        run(os.environ.get("JAVAC", "javac"), "--release", "17", "-d", classes, stub, runner, RESOLVER)
        for case, (expected, co, call) in CASES.items():
            apk = fixture(tmp / case, case, co, call)
            run("java", "-cp", classes, PKG + ".Check", apk, str(expected).lower(), co)
            print(case + ": pass", flush=True)


if __name__ == "__main__":
    main()
