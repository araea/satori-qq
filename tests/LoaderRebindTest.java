package com.satori.qq.qq;

import com.satori.qq.xp.Xp;
import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * RFix/Tinker can keep the real MobileQQ class in a child classloader while the loader passed
 * by native only sees an empty twin. mobileQQ() must find a candidate loader, rebind the shared
 * Ref (clearing its class cache and bumping epoch), and return the live MobileQQ object.
 */
public final class LoaderRebindTest {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("loader-rebind");
        Path src = root.resolve("mqq/app/MobileQQ.java");
        Files.createDirectories(src.getParent());
        Files.writeString(src, String.join("\n",
                "package mqq.app;",
                "public class MobileQQ {",
                "  public static MobileQQ sMobileQQ = new MobileQQ();",
                "  public static MobileQQ getMobileQQ() { return sMobileQQ; }",
                "  public Object peekAppRuntime() { return null; }",
                "}"), StandardCharsets.UTF_8);
        File classes = root.resolve("classes").toFile();
        if (!classes.mkdirs()) throw new AssertionError("mkdir");
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) throw new AssertionError("no system javac");
        int rc = javac.run(null, null, null, "-d", classes.getAbsolutePath(), src.toString());
        if (rc != 0) throw new AssertionError("compile failed");

        URLClassLoader child = new URLClassLoader(new URL[]{classes.toURI().toURL()},
                LoaderRebindTest.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("mqq.app.")) {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> c = findLoadedClass(name);
                        if (c == null) c = findClass(name);
                        if (resolve) resolveClass(c);
                        return c;
                    }
                }
                return super.loadClass(name, resolve);
            }
        };
        // Parent/base loader has no mqq.app.MobileQQ at all (or would have an empty copy).
        // Xp.host() represents the candidate loader discovered from the Application graph.
        Xp.attach(child, "com.tencent.mobileqq");
        QQClient qq = new QQClient(LoaderRebindTest.class.getClassLoader(), false);
        Method mobileQQ = QQClient.class.getDeclaredMethod("mobileQQ");
        mobileQQ.setAccessible(true);
        Object app = mobileQQ.invoke(qq);
        check(app != null, "mobileQQ found through child loader");
        check("mqq.app.MobileQQ".equals(app.getClass().getName()), "returned the real MobileQQ");
        check(app.getClass().getClassLoader() == child, "class came from the candidate child loader");
        check(qq.ref.cl == child, "shared Ref was rebound to the child loader");
        check(qq.ref.epoch() >= 1, "Ref epoch bumped on rebind");
        Method get = app.getClass().getMethod("getMobileQQ");
        check(get.invoke(null) == app, "static MobileQQ.getMobileQQ resolves in child loader");
        System.out.println("LoaderRebindTest OK");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
