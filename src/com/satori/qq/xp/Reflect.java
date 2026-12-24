package com.satori.qq.xp;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 反射门面：对 {@code java.lang.reflect} 的一层薄封装，给 {@code Ref}（读 QQ 混淆类的唯一入口）
 * 与其它调用点用。
 *
 * <p>热路径（消息转换、历史、群成员、内核调用）每秒钟会走几千到几万次反射。这里按 Class 缓存
 * 字段、方法重载、构造器与解析结果，且只设置一次 setAccessible；不再为每次调用拼签名串、
 * 重复遍历类层级。两条语义保持不变：装箱值可以匹配原始类型；被调方法抛出的异常原样再抛。</p>
 */
public final class Reflect {

    private static final Object MISSING = new Object();

    private Reflect() {}

    /**
     * 每个 Class 一份缓存。不能用 {@code java.lang.ClassValue}：它是 Android 14（API 34）才有的
     * API，minSdk 26 的设备加载到这个类就会 NoClassDefFoundError（0.60.0-0.62.4 的线上事故）。
     * QQ 的类在进程生命周期内不会卸载，用 ConcurrentHashMap 足够，且热路径仍是一次查表。
     */
    private static final ConcurrentHashMap<Class<?>, ClassCache> CACHE = new ConcurrentHashMap<>();

    private static ClassCache cache(Class<?> type) {
        ClassCache c = CACHE.get(type);
        if (c != null) return c;
        ClassCache fresh = new ClassCache(type);
        ClassCache raced = CACHE.putIfAbsent(type, fresh);
        return raced == null ? fresh : raced;
    }

    private static final class ClassCache {
        final Class<?> type;
        final List<Class<?>> hierarchy;
        final ConcurrentHashMap<String, Object> fields = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, Object> methods0 = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, Object> methods0Static = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, Object> methodsByName = new ConcurrentHashMap<>();
        final ConcurrentHashMap<MethodKey, Object> methods = new ConcurrentHashMap<>();
        final ConcurrentHashMap<CtorKey, Object> ctors = new ConcurrentHashMap<>();

        ClassCache(Class<?> type) {
            this.type = type;
            this.hierarchy = hierarchy(type);
        }

        Field field(String name) {
            Object cached = fields.get(name);
            if (cached != null) return cached == MISSING ? null : (Field) cached;
            Field found = null;
            for (Class<?> c : hierarchy) {
                try {
                    found = c.getDeclaredField(name);
                    fieldSetAccessible(found);
                    break;
                } catch (NoSuchFieldException ignore) {
                    // Keep walking: QQ wrappers sometimes inherit fields from generated bases.
                } catch (Throwable unusable) {
                    break;
                }
            }
            Object value = found == null ? MISSING : found;
            Object raced = fields.putIfAbsent(name, value);
            if (raced != null) value = raced;
            return value == MISSING ? null : (Field) value;
        }

        Method[] methodsNamed(String name) {
            Object cached = methodsByName.get(name);
            if (cached != null) return (Method[]) cached;
            ArrayList<Method> found = new ArrayList<>(4);
            for (Class<?> c : hierarchy) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name)) found.add(m);
                }
            }
            Method[] arr = found.toArray(new Method[0]);
            Object raced = methodsByName.putIfAbsent(name, arr);
            return raced == null ? arr : (Method[]) raced;
        }
    }

    private static void fieldSetAccessible(Field field) {
        try { field.setAccessible(true); } catch (Throwable ignore) {}
    }

    private static void methodSetAccessible(Method method) {
        try { method.setAccessible(true); } catch (Throwable ignore) {}
    }

    private static void ctorSetAccessible(Constructor<?> ctor) {
        try { ctor.setAccessible(true); } catch (Throwable ignore) {}
    }

    public static Class<?> findClass(String className, ClassLoader classLoader) {
        if (classLoader == null) classLoader = Reflect.class.getClassLoader();
        try {
            return Class.forName(className, false, classLoader);
        } catch (ClassNotFoundException e) {
            throw new NoClassDefFoundError(className);
        }
    }

    public static Class<?> findClassIfExists(String className, ClassLoader classLoader) {
        try {
            return findClass(className, classLoader);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------ constructors

    private static final Class<?>[] NO_CLASSES = new Class<?>[0];

    public static Object newInstance(Class<?> clazz, Object... args) {
        Object[] values = args == null ? new Object[0] : args;
        return newInstance(clazz, typesOf(values), values);
    }

    public static Object newInstance(Class<?> clazz, Class<?>[] parameterTypes, Object[] args) {
        Constructor<?> ctor = findConstructor(clazz, parameterTypes == null ? NO_CLASSES : parameterTypes);
        if (ctor == null) {
            throw new NoSuchMethodError(clazz.getName() + ".<init>" + describe(parameterTypes));
        }
        try {
            return ctor.newInstance(args == null ? new Object[0] : args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InstantiationException e) {
            throw new InstantiationError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw sneaky(e.getCause());
        }
    }

    private static final class CtorKey {
        final Class<?>[] types;
        final int hash;
        CtorKey(Class<?>[] types) {
            this.types = types;
            this.hash = Arrays.hashCode(types);
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof CtorKey key && Arrays.equals(types, key.types);
        }
    }

    private static Constructor<?> findConstructor(Class<?> clazz, Class<?>[] actual) {
        ClassCache cache = cache(clazz);
        CtorKey key = new CtorKey(actual);
        Object cached = cache.ctors.get(key);
        if (cached != null) return cached == MISSING ? null : (Constructor<?>) cached;
        Constructor<?> found = null;
        Constructor<?> loose = null;
        for (Constructor<?> c : clazz.getDeclaredConstructors()) {
            Class<?>[] params = c.getParameterTypes();
            if (params.length != actual.length) continue;
            if (matchesExactly(params, actual)) { found = c; break; }
            if (loose == null && matchesLoosely(params, actual)) loose = c;
        }
        if (found == null) found = loose;
        if (found != null) ctorSetAccessible(found);
        Object raced = cache.ctors.putIfAbsent(key, found == null ? MISSING : found);
        if (raced != null) return raced == MISSING ? null : (Constructor<?>) raced;
        return found;
    }

    // ------------------------------------------------------------ methods

    public static Object callMethod(Object obj, String methodName, Object... args) {
        if (methodName == null) throw new IllegalArgumentException("methodName must not be null");
        if (obj == null) throw new NullPointerException("object must not be null");
        Object[] values = args == null ? new Object[0] : args;
        if (values.length == 0) return callMethod0(obj, methodName);
        Class<?>[] types = typesOf(values);
        Method m = resolve(obj.getClass(), methodName, types, false);
        if (m == null) throw missing(obj.getClass(), methodName, types);
        return invoke(m, obj, methodName, values);
    }

    /** Zero-argument fast path: avoids allocating a Class[]/key on the most common calls. */
    public static Object callMethod0(Object obj, String methodName) {
        if (methodName == null) throw new IllegalArgumentException("methodName must not be null");
        if (obj == null) throw new NullPointerException("object must not be null");
        Method m = resolve(obj.getClass(), methodName, NO_CLASSES, false);
        if (m == null) throw missing(obj.getClass(), methodName, NO_CLASSES);
        return invoke(m, obj, methodName, null);
    }

    /** 宿主代理上允许不存在的零参入口。未提供时跳过，真正的调用异常仍交给调用方。 */
    public static Object callOptionalMethod0(Object obj, String methodName) {
        if (obj == null) return null;
        Method m = resolve(obj.getClass(), methodName, NO_CLASSES, false);
        return m == null ? null : invoke(m, obj, methodName, null);
    }

    public static Object callMethod(Object obj, String methodName, Class<?>[] parameterTypes,
                                    Object... args) {
        if (methodName == null) throw new IllegalArgumentException("methodName must not be null");
        if (obj == null) throw new NullPointerException("object must not be null");
        Class<?>[] types = parameterTypes == null ? NO_CLASSES : parameterTypes;
        Method m = resolve(obj.getClass(), methodName, types, false);
        if (m == null) throw missing(obj.getClass(), methodName, types);
        return invoke(m, obj, methodName, args);
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Object... args) {
        if (methodName == null) throw new IllegalArgumentException("methodName must not be null");
        Object[] values = args == null ? new Object[0] : args;
        Class<?>[] types = typesOf(values);
        Method m = resolve(clazz, methodName, types, true);
        if (m == null) throw missing(clazz, methodName, types);
        return invoke(m, null, methodName, values);
    }

    // ------------------------------------------------------------ 签名对不上的记录

    /** 最近对不上的调用：「类.方法(实参)」→ 新版里同名方法的真实签名。QQ 升级后先看这里。 */
    private static final Map<String, String> MISMATCHES = new ConcurrentHashMap<>();

    /**
     * 找不到方法时把同名方法的现有签名一并带上：QQ 改了参数，错误信息里就写着新的长什么样，
     * 不必再开 jadx。也记进 {@link #mismatches()}，由 {@code internal/compat} 的 observed 带出。
     */
    private static NoSuchMethodError missing(Class<?> clazz, String name, Class<?>[] given) {
        Set<String> have = new LinkedHashSet<>();
        for (Class<?> c : hierarchy(clazz)) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name)) have.add(name + describe(m.getParameterTypes()));
                if (have.size() >= 8) break;
            }
            if (have.size() >= 8) break;
        }
        String key = clazz.getName() + "." + name + describe(given);
        String detail = have.isEmpty() ? "no method named " + name : "have " + String.join("; ", have);
        if (MISMATCHES.size() < 64) MISMATCHES.put(key, detail);
        return new NoSuchMethodError(key + " — " + detail);
    }

    /**
     * 本进程里遇到过的方法签名错位，给自检用。字段不记：转换代码大量按「有就读」探测可选字段，
     * 记下来全是噪声；结构体字段由 Compat 的静态表核对。有意的退路（先试新签名、不行换旧的）
     * 也会在这里留一行，看的时候以 calls 里的失败计数为准。
     */
    public static Map<String, String> mismatches() {
        return new TreeMap<>(MISMATCHES);
    }

    private static Object invoke(Method method, Object target, String methodName, Object[] args) {
        if (method == null) throw new NoSuchMethodError(methodName);
        try {
            return method.invoke(Modifier.isStatic(method.getModifiers()) ? null : target,
                    args == null ? new Object[0] : args);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        } catch (InvocationTargetException e) {
            throw sneaky(e.getCause());
        }
    }

    // ------------------------------------------------------------ fields

    /** Field lookup using the per-Class cache; returns null instead of throwing when absent. */
    public static Field findFieldOrNull(Class<?> clazz, String fieldName) {
        return cache(clazz).field(fieldName);
    }

    public static Field findField(Class<?> clazz, String fieldName) {
        Field field = findFieldOrNull(clazz, fieldName);
        if (field != null) return field;
        throw new NoSuchFieldError(clazz.getName() + '#' + fieldName);
    }

    public static Object getObjectField(Object obj, String fieldName) {
        if (obj == null) throw new NullPointerException("object must not be null");
        try {
            return findField(obj.getClass(), fieldName).get(obj);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static void setObjectField(Object obj, String fieldName, Object value) {
        if (obj == null) throw new NullPointerException("object must not be null");
        try {
            findField(obj.getClass(), fieldName).set(obj, value);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static long getLongField(Object obj, String fieldName) {
        if (obj == null) throw new NullPointerException("object must not be null");
        Field field = findField(obj.getClass(), fieldName);
        try {
            Class<?> type = field.getType();
            if (type == long.class) return field.getLong(obj);
            if (type == int.class) return field.getInt(obj);
            if (type == short.class) return field.getShort(obj);
            if (type == byte.class) return field.getByte(obj);
            Object value = field.get(obj);
            return value instanceof Number n ? n.longValue() : 0L;
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    public static Object getStaticObjectField(Class<?> clazz, String fieldName) {
        Field field = findField(clazz, fieldName);
        if (!Modifier.isStatic(field.getModifiers())) {
            throw new IllegalStateException(fieldName + " is not static");
        }
        try {
            return field.get(null);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    // ---------------------------------------------------------------- matching

    private static final class MethodKey {
        final String name;
        final Class<?>[] types;
        final int hash;
        final boolean staticOnly;
        MethodKey(String name, Class<?>[] types, boolean staticOnly) {
            this.name = name;
            this.types = types;
            this.staticOnly = staticOnly;
            int h = name.hashCode() * 31 + (staticOnly ? 1 : 0);
            for (Class<?> t : types) h = h * 31 + (t == null ? 0 : t.hashCode());
            this.hash = h;
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof MethodKey key)) return false;
            return staticOnly == key.staticOnly && name.equals(key.name) && Arrays.equals(types, key.types);
        }
    }

    /**
     * Prefers an exact match, then a match that only needs widening; instance methods win over
     * static ones with the same shape.
     */
    private static Method resolve(Class<?> clazz, String name, Class<?>[] actual, boolean staticOnly) {
        ClassCache cache = cache(clazz);
        if (actual.length == 0) {
            ConcurrentHashMap<String, Object> zero = staticOnly ? cache.methods0Static : cache.methods0;
            Object cached0 = zero.get(name);
            if (cached0 != null) return cached0 == MISSING ? null : (Method) cached0;
            Method found0 = null;
            for (Method m : cache.methodsNamed(name)) {
                boolean isStatic = Modifier.isStatic(m.getModifiers());
                if (staticOnly && !isStatic) continue;
                if (m.getParameterCount() != 0) continue;
                if (found0 == null || (!isStatic && Modifier.isStatic(found0.getModifiers()))) found0 = m;
                if (!isStatic) break;
            }
            if (found0 != null) methodSetAccessible(found0);
            Object raced0 = zero.putIfAbsent(name, found0 == null ? MISSING : found0);
            if (raced0 != null) return raced0 == MISSING ? null : (Method) raced0;
            return found0;
        }
        MethodKey key = new MethodKey(name, actual, staticOnly);
        Object cached = cache.methods.get(key);
        if (cached != null) return cached == MISSING ? null : (Method) cached;

        Method instanceExact = null, staticExact = null, instanceLoose = null, staticLoose = null;
        for (Method m : cache.methodsNamed(name)) {
            boolean isStatic = Modifier.isStatic(m.getModifiers());
            if (staticOnly && !isStatic) continue;
            Class<?>[] params = m.getParameterTypes();
            if (params.length != actual.length) continue;
            if (matchesExactly(params, actual)) {
                if (isStatic) { if (staticExact == null) staticExact = m; }
                else if (instanceExact == null) instanceExact = m;
            } else if (matchesLoosely(params, actual)) {
                if (isStatic) { if (staticLoose == null) staticLoose = m; }
                else if (instanceLoose == null) instanceLoose = m;
            }
            if (instanceExact != null) break;
        }
        Method found = instanceExact != null ? instanceExact
                : staticExact != null ? staticExact
                : instanceLoose != null ? instanceLoose : staticLoose;
        if (found != null) methodSetAccessible(found);
        Object raced = cache.methods.putIfAbsent(key, found == null ? MISSING : found);
        if (raced != null) return raced == MISSING ? null : (Method) raced;
        return found;
    }

    /** The class, its superclasses, and every interface reachable from them. */
    private static List<Class<?>> hierarchy(Class<?> clazz) {
        Set<Class<?>> seen = new LinkedHashSet<>();
        List<Class<?>> out = new ArrayList<>();
        List<Class<?>> queue = new ArrayList<>();
        queue.add(clazz);
        while (!queue.isEmpty()) {
            Class<?> c = queue.remove(0);
            if (c == null || !seen.add(c)) continue;
            out.add(c);
            Class<?> superclass = c.getSuperclass();
            if (superclass != null) queue.add(superclass);
            for (Class<?> i : c.getInterfaces()) queue.add(i);
        }
        return out;
    }

    private static boolean matchesExactly(Class<?>[] declared, Class<?>[] actual) {
        for (int i = 0; i < declared.length; i++) {
            if (actual[i] == null) return false;
            if (box(declared[i]) != box(actual[i])) return false;
        }
        return true;
    }

    private static boolean matchesLoosely(Class<?>[] declared, Class<?>[] actual) {
        for (int i = 0; i < declared.length; i++) {
            if (actual[i] == null) {
                // A null argument fits anything but a primitive parameter.
                if (declared[i].isPrimitive()) return false;
            } else if (!box(declared[i]).isAssignableFrom(box(actual[i]))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 按实参的运行时类型推断形参类型。
     *
     * <p>**传进来的 {@code Class} 对象就是一个 Class 类型的实参**，不是「形参类型提示」——
     * 需要提示时用带 {@code parameterTypes} 的那个重载。这里曾经把 Class 当成提示，导致
     * {@code getRuntimeService(IKernelService.class, "")} 这类调用按
     * {@code [IKernelService, String]} 去匹配，一个方法都对不上，抛 NoSuchMethodError
     * （2026-09-19 实测：会话抓不到、ExtraSvc 全废）。
     */
    private static Class<?>[] typesOf(Object[] args) {
        if (args == null || args.length == 0) return NO_CLASSES;
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            types[i] = args[i] == null ? null : args[i].getClass();
        }
        return types;
    }

    private static Class<?> box(Class<?> type) {
        if (type == null || !type.isPrimitive()) return type;
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == boolean.class) return Boolean.class;
        if (type == double.class) return Double.class;
        if (type == float.class) return Float.class;
        if (type == short.class) return Short.class;
        if (type == byte.class) return Byte.class;
        if (type == char.class) return Character.class;
        return type;
    }

    private static String describe(Class<?>[] types) {
        StringBuilder sb = new StringBuilder("(");
        if (types != null) {
            for (int i = 0; i < types.length; i++) {
                if (i > 0) sb.append(',');
                sb.append(types[i] == null ? "null" : types[i].getSimpleName());
            }
        }
        return sb.append(')').toString();
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneaky(Throwable t) throws T {
        throw (T) t;
    }
}
