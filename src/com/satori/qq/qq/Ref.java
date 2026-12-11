package com.satori.qq.qq;

import com.satori.qq.xp.Reflect;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.ConcurrentHashMap;

/** Thin reflection facade bound to QQ's ClassLoader (all QQ classes are obfuscated / off-classpath). */
public final class Ref {
    /** getOrNull 的字段解析缓存：消息/事件转换每条记录要读几十个字段，逐次 getDeclaredField 很贵。 */
    private static final Object MISSING = new Object();
    private static final ConcurrentHashMap<String, Object> OPTIONAL_FIELDS = new ConcurrentHashMap<>();

    public final ClassLoader cl;
    public Ref(ClassLoader cl) { this.cl = cl; }

    public Class<?> cls(String name) { return Reflect.findClass(name, cl); }
    public Class<?> clsOrNull(String name) { return Reflect.findClassIfExists(name, cl); }

    public Object neu(String clsName, Object... args) { return Reflect.newInstance(cls(clsName), args); }
    public Object neu(Class<?> c, Object... args) { return Reflect.newInstance(c, args); }
    public Object neuTyped(String clsName, Class<?>[] types, Object[] args) { return Reflect.newInstance(cls(clsName), types, args); }

    public Object call(Object o, String m, Object... args) { return Reflect.callMethod(o, m, args); }
    public Object callTyped(Object o, String m, Class<?>[] types, Object... args) {
        return Reflect.callMethod(o, m, types, args);
    }
    public Object callS(String clsName, String m, Object... args) { return Reflect.callStaticMethod(cls(clsName), m, args); }
    public Object callS(Class<?> c, String m, Object... args) { return Reflect.callStaticMethod(c, m, args); }

    public Object get(Object o, String f) { return Reflect.getObjectField(o, f); }
    /**
     * Read an optional field without asking Reflect to resolve a field that may not exist.
     * QQ occasionally removes nativeinterface fields between releases; those compatibility probes
     * must fall through instead of aborting the whole message conversion.
     */
    public Object getOrNull(Object o, String f) {
        if (o == null || f == null || f.isEmpty()) return null;
        Class<?> type = o.getClass();
        String key = type.getName() + '\0' + f;
        Object cached = OPTIONAL_FIELDS.get(key);
        if (cached == null) {
            Field found = null;
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    found = c.getDeclaredField(f);
                    found.setAccessible(true);
                    break;
                } catch (NoSuchFieldException ignore) {
                    // Keep walking: QQ wrappers sometimes inherit fields from a generated base class.
                } catch (Throwable ignore) {
                    break;
                }
            }
            cached = found == null ? MISSING : found;
            if (OPTIONAL_FIELDS.size() < 8192) OPTIONAL_FIELDS.put(key, cached);
        }
        if (cached == MISSING) return null;
        try {
            return ((Field) cached).get(o);
        } catch (Throwable ignore) {
            return null;
        }
    }
    public long getLong(Object o, String f) {
        try {
            Object v = Reflect.getObjectField(o, f);
            if (v instanceof Number number) return number.longValue();
            if (v != null) {
                try { return Long.parseLong(String.valueOf(v).trim()); } catch (Exception ignore) {}
            }
        } catch (Throwable ignore) {}
        try { return Reflect.getLongField(o, f); } catch (Throwable ignore) {}
        return 0;
    }
    public void set(Object o, String f, Object v) { Reflect.setObjectField(o, f, v); }
    /** Public field write that accepts boxed numbers for primitive ints/longs. */
    public void put(Object o, String f, Object v) {
        try {
            Field field = Reflect.findField(o.getClass(), f);
            field.setAccessible(true);
            Class<?> t = field.getType();
            if (t == int.class) field.setInt(o, v == null ? 0 : ((Number) v).intValue());
            else if (t == long.class) field.setLong(o, v == null ? 0L : ((Number) v).longValue());
            else if (t == boolean.class) field.setBoolean(o, v instanceof Boolean flag ? flag : false);
            else field.set(o, v);
        } catch (Throwable e) {
            set(o, f, v);
        }
    }
    public Object getStatic(String clsName, String f) { return Reflect.getStaticObjectField(cls(clsName), f); }

    /** A no-op proxy of the given callback interface (for fire-and-forget kernel calls). */
    public Object nullCb(String cbClass) {
        return Proxy.newProxyInstance(cl, new Class[]{cls(cbClass)}, (p, m, a) -> null);
    }

    public static long asLong(Object o) { return o == null ? 0 : ((Number) o).longValue(); }
    public static int asInt(Object o) { return o == null ? 0 : ((Number) o).intValue(); }
    public static String asStr(Object o) { return o == null ? "" : String.valueOf(o); }
    public static boolean asBool(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof Number n) return n.intValue() != 0;
        return false;
    }
    /** 内核枚举的名字；不是枚举就取它的字符串形式，null 是空串。 */
    public static String enumName(Object e) {
        return e instanceof Enum<?> named ? named.name() : asStr(e);
    }
}
