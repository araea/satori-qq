package com.satori.qq.qq;

import com.satori.qq.xp.Reflect;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Thin reflection facade bound to QQ's ClassLoader (all QQ classes are obfuscated / off-classpath). */
public final class Ref {
    /** Class.forName 每次都走宿主 ClassLoader，热路径上同一个名字会被问成千上万次。 */
    private final ConcurrentHashMap<String, Class<?>> classes = new ConcurrentHashMap<>();

    public volatile ClassLoader cl;
    private final AtomicLong epoch = new AtomicLong();

    public Ref(ClassLoader cl) { this.cl = cl; }

    /**
     * Switch to the classloader that actually owns QQ's live Application classes.
     * RFix/Tinker can load the real MobileQQ and kernel classes in a child loader; looking
     * them up through the base APK loader yields a second set of classes with empty statics.
     * Cached classes are dropped so every caller of this shared Ref follows the switch.
     */
    public synchronized boolean rebind(ClassLoader loader) {
        if (loader == null || loader == cl) return false;
        cl = loader;
        classes.clear();
        epoch.incrementAndGet();
        return true;
    }

    public long epoch() {
        return epoch.get();
    }

    public Class<?> cls(String name) {
        Class<?> cached = classes.get(name);
        if (cached != null) return cached;
        Class<?> found = Reflect.findClass(name, cl);
        Class<?> raced = classes.putIfAbsent(name, found);
        return raced == null ? found : raced;
    }

    public Class<?> clsOrNull(String name) {
        Class<?> cached = classes.get(name);
        if (cached != null) return cached;
        Class<?> found = Reflect.findClassIfExists(name, cl);
        if (found == null) return null;
        Class<?> raced = classes.putIfAbsent(name, found);
        return raced == null ? found : raced;
    }

    public Object neu(String clsName, Object... args) { return Reflect.newInstance(cls(clsName), args); }
    public Object neu(Class<?> c, Object... args) { return Reflect.newInstance(c, args); }
    public Object neuTyped(String clsName, Class<?>[] types, Object[] args) { return Reflect.newInstance(cls(clsName), types, args); }

    public Object call(Object o, String m, Object... args) {
        if (args == null || args.length == 0) return Reflect.callMethod0(o, m);
        return Reflect.callMethod(o, m, args);
    }
    public Object callTyped(Object o, String m, Class<?>[] types, Object... args) {
        return Reflect.callMethod(o, m, types, args);
    }
    public Object callS(String clsName, String m, Object... args) {
        return args == null || args.length == 0
                ? Reflect.callStaticMethod(cls(clsName), m)
                : Reflect.callStaticMethod(cls(clsName), m, args);
    }
    public Object callS(Class<?> c, String m, Object... args) {
        return args == null || args.length == 0
                ? Reflect.callStaticMethod(c, m)
                : Reflect.callStaticMethod(c, m, args);
    }

    public Object get(Object o, String f) { return Reflect.getObjectField(o, f); }

    /**
     * Read an optional field without throwing when QQ removes it between releases.
     * The per-Class field cache means a miss is a single map lookup after the first probe.
     */
    public Object getOrNull(Object o, String f) {
        if (o == null || f == null || f.isEmpty()) return null;
        Field field = Reflect.findFieldOrNull(o.getClass(), f);
        if (field == null) return null;
        try {
            return field.get(o);
        } catch (Throwable ignore) {
            return null;
        }
    }

    public long getLong(Object o, String f) {
        if (o == null || f == null || f.isEmpty()) return 0;
        Field field = Reflect.findFieldOrNull(o.getClass(), f);
        if (field == null) return 0;
        try {
            Class<?> type = field.getType();
            if (type == long.class) return field.getLong(o);
            if (type == int.class) return field.getInt(o);
            if (type == short.class) return field.getShort(o);
            if (type == byte.class) return field.getByte(o);
            Object v = field.get(o);
            if (v instanceof Number number) return number.longValue();
            if (v != null) {
                try { return Long.parseLong(String.valueOf(v).trim()); } catch (Exception ignore) {}
            }
        } catch (Throwable ignore) {}
        return 0;
    }

    public void set(Object o, String f, Object v) { Reflect.setObjectField(o, f, v); }

    /** Public field write that accepts boxed numbers for primitive ints/longs. */
    public void put(Object o, String f, Object v) {
        try {
            Field field = Reflect.findField(o.getClass(), f);
            Class<?> t = field.getType();
            if (t == int.class) field.setInt(o, v == null ? 0 : ((Number) v).intValue());
            else if (t == long.class) field.setLong(o, v == null ? 0L : ((Number) v).longValue());
            else if (t == short.class) field.setShort(o, v == null ? (short) 0 : ((Number) v).shortValue());
            else if (t == byte.class) field.setByte(o, v == null ? (byte) 0 : ((Number) v).byteValue());
            else if (t == boolean.class) field.setBoolean(o, v instanceof Boolean flag ? flag : false);
            else if (t == double.class) field.setDouble(o, v == null ? 0d : ((Number) v).doubleValue());
            else if (t == float.class) field.setFloat(o, v == null ? 0f : ((Number) v).floatValue());
            else field.set(o, v);
        } catch (Throwable e) {
            set(o, f, v);
        }
    }
    public Object getStatic(String clsName, String f) { return Reflect.getStaticObjectField(cls(clsName), f); }

    /** A no-op proxy of the given callback interface (for fire-and-forget kernel calls). */
    public Object nullCb(String cbClass) {
        Class<?> cb = cls(cbClass);
        return Proxy.newProxyInstance(cl, new Class[]{cb}, (p, m, a) -> null);
    }

    public static long asLong(Object o) {
        if (o == null) return 0;
        if (o instanceof Number n) return n.longValue();
        Class<?> c = o.getClass();
        if (c == String.class) {
            try { return Long.parseLong(((String) o).trim()); } catch (Exception ignore) { return 0; }
        }
        if (c == Boolean.class) return ((Boolean) o) ? 1 : 0;
        if (o instanceof CharSequence cs) {
            try { return Long.parseLong(cs.toString().trim()); } catch (Exception ignore) { return 0; }
        }
        try { return ((Number) o).longValue(); } catch (Throwable ignore) { return 0; }
    }
    public static int asInt(Object o) {
        if (o == null) return 0;
        if (o instanceof Number n) return n.intValue();
        Class<?> c = o.getClass();
        if (c == String.class) {
            try { return Integer.parseInt(((String) o).trim()); } catch (Exception ignore) { return 0; }
        }
        if (c == Boolean.class) return ((Boolean) o) ? 1 : 0;
        if (o instanceof CharSequence cs) {
            try { return Integer.parseInt(cs.toString().trim()); } catch (Exception ignore) { return 0; }
        }
        try { return ((Number) o).intValue(); } catch (Throwable ignore) { return 0; }
    }
    public static String asStr(Object o) {
        if (o == null) return "";
        if (o instanceof String s) return s;
        return String.valueOf(o);
    }
    public static boolean asBool(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        if (o instanceof CharSequence cs) return "true".equalsIgnoreCase(cs.toString().trim());
        return false;
    }
    /** 内核枚举的名字；不是枚举就取它的字符串形式，null 是空串。 */
    public static String enumName(Object e) {
        return e instanceof Enum<?> named ? named.name() : asStr(e);
    }
}
