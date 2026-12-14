package io.github.hyperos.lefticons;

import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * Minimal reflection and libxposed API 101 hook wrapper.
 */
public final class ReflectHook {

    private static final String TAG = "HyperOSLeftIcons";
    public static volatile XposedInterface moduleInst;
    /** Debug logging switch, controlled by settings (Prefs.KEY_DEBUG). Defaults to false in 1.0.7. */
    public static volatile boolean debug = false;

    private static final class Sentinels {
        @SuppressWarnings("unused")
        private int missing;

        @SuppressWarnings("unused")
        private void missing() {
        }
    }

    private static final Field MISSING_FIELD = initMissingField();
    private static final Method MISSING_METHOD = initMissingMethod();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Field>> FIELD_CACHE =
            new ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Field>>();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Method>> METHOD_CACHE =
            new ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Method>>();

    private static Field initMissingField() {
        try {
            return Sentinels.class.getDeclaredField("missing");
        } catch (NoSuchFieldException e) {
            throw new AssertionError(e);
        }
    }

    private static Method initMissingMethod() {
        try {
            return Sentinels.class.getDeclaredMethod("missing");
        } catch (NoSuchMethodException e) {
            throw new AssertionError(e);
        }
    }

    private ReflectHook() {
    }

    public static final class HookParam {
        private final Member member;
        private final Object thisObject;
        private final Object[] args;
        private Object result;
        private boolean returnEarly;
        private boolean inAfter;

        HookParam(Member member, Object thisObject, Object[] args) {
            this.member = member;
            this.thisObject = thisObject;
            this.args = args;
        }

        public Member getMember() {
            return member;
        }

        public Object getThisObject() {
            return thisObject;
        }

        public Object[] getArgs() {
            return args;
        }

        public Object getResult() {
            return result;
        }

        public void setResult(Object result) {
            this.result = result;
        }

        public void returnAndSkip(Object result) {
            if (inAfter) {
                throw new IllegalStateException("returnAndSkip can only be called in before()");
            }
            this.result = result;
            this.returnEarly = true;
        }

        boolean isReturnEarly() {
            return returnEarly;
        }

        void enterAfter(Object result) {
            this.result = result;
            this.inAfter = true;
        }
    }

    public static class MethodHook {
        public final int priority;

        public MethodHook() {
            this(XposedInterface.PRIORITY_DEFAULT);
        }

        public MethodHook(int priority) {
            this.priority = priority;
        }

        protected void before(HookParam param) throws Throwable {
        }

        protected void after(HookParam param) throws Throwable {
        }
    }

    private static XposedInterface.Hooker wrapHooker(final MethodHook hook) {
        return chain -> {
            Member member = chain.getExecutable();
            Object[] args = chain.getArgs().toArray(new Object[0]);
            HookParam param = new HookParam(member, chain.getThisObject(), args);
            // Never let a module exception crash SystemUI; always log full stack.
            try {
                hook.before(param);
            } catch (Throwable t) {
                logE("[exec] before() failed on " + member, t);
            }
            Object res = param.isReturnEarly() ? param.getResult() : chain.proceed(param.args);
            param.enterAfter(res);
            try {
                hook.after(param);
            } catch (Throwable t) {
                logE("[exec] after() failed on " + member, t);
            }
            return param.getResult();
        };
    }

    // NOTE: field logs from the target device (Xiaomi 15 / HyperOS 4.0.4.0, LSPosed 2.2.2)
    // show that only E-level module log entries are persisted to modules_*.log; INFO/DEBUG
    // entries never appear. Route all diagnostic output through ERROR so it is always captured.
    // Messages carry [init]/[register]/[exec]/[move]/[diag]/[icon] prefixes to distinguish them.
    public static void logI(String msg) {
        if (moduleInst != null) {
            moduleInst.log(Log.ERROR, TAG, msg);
        } else {
            Log.e(TAG, msg);
        }
    }

    public static void logE(String msg, Throwable tr) {
        if (moduleInst != null) {
            moduleInst.log(Log.ERROR, TAG, msg, tr);
        } else {
            Log.e(TAG, msg, tr);
        }
    }

    public static void logD(String msg) {
        if (!debug) return;
        if (moduleInst != null) {
            moduleInst.log(Log.ERROR, TAG, msg);
        } else {
            Log.e(TAG, msg);
        }
    }

    /**
     * Diagnostic: dump the real runtime structure (fields + methods) of a SystemUI class,
     * walking up the superclass chain until the first android.* framework class.
     */
    public static void dumpClassStructure(Class<?> cls, String label) {
        if (!debug || cls == null) return;
        StringBuilder sb = new StringBuilder("[diag] class ").append(label).append(" = ").append(cls.getName());
        for (Class<?> s = cls.getSuperclass(); s != null && s != Object.class; s = s.getSuperclass()) {
            sb.append(" extends ").append(s.getName());
        }
        logD(sb.toString());
        for (Class<?> cur = cls; cur != null && !cur.getName().startsWith("android."); cur = cur.getSuperclass()) {
            for (Field f : cur.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                logD("[diag] field " + cur.getSimpleName() + "." + f.getName() + " : " + f.getType().getSimpleName());
            }
            for (Method m : cur.getDeclaredMethods()) {
                StringBuilder ms = new StringBuilder("[diag] method ").append(cur.getSimpleName()).append(".").append(m.getName()).append("(");
                Class<?>[] pts = m.getParameterTypes();
                for (int i = 0; i < pts.length; i++) {
                    if (i > 0) ms.append(",");
                    ms.append(pts[i].getSimpleName());
                }
                ms.append(") -> ").append(m.getReturnType().getSimpleName());
                logD(ms.toString());
            }
        }
    }

    /**
     * Diagnostic: dump current values of all primitive/String instance fields declared
     * between obj's class and stopAt (exclusive), skipping android.* framework classes.
     */
    public static void dumpPrimitiveFields(Object obj, Class<?> stopAt, String label) {
        if (!debug || obj == null) return;
        StringBuilder sb = new StringBuilder(label);
        for (Class<?> cur = obj.getClass(); cur != null && cur != stopAt && !cur.getName().startsWith("android."); cur = cur.getSuperclass()) {
            for (Field f : cur.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> t = f.getType();
                if (!t.isPrimitive() && t != String.class) continue;
                try {
                    f.setAccessible(true);
                    sb.append("\n  ").append(f.getName()).append("=").append(f.get(obj));
                } catch (Throwable ignored) {
                }
            }
        }
        logD(sb.toString());
    }

    public static Class<?> findClassIfExists(String className, ClassLoader cl) {
        if (className == null || cl == null) return null;
        try {
            return Class.forName(className, false, cl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean hookMethodSilently(String className, ClassLoader cl, String methodName, Object... typesAndHook) {
        Class<?> clazz = findClassIfExists(className, cl);
        if (clazz == null) {
            logD("[register] class not found: " + className);
            return false;
        }
        return hookMethodSilently(clazz, methodName, typesAndHook);
    }

    public static boolean hookMethodSilently(Class<?> clazz, String methodName, Object... typesAndHook) {
        if (clazz == null || moduleInst == null || typesAndHook.length == 0) return false;
        Object last = typesAndHook[typesAndHook.length - 1];
        if (!(last instanceof MethodHook)) return false;
        MethodHook hook = (MethodHook) last;

        Class<?>[] paramTypes = new Class<?>[typesAndHook.length - 1];
        for (int i = 0; i < paramTypes.length; i++) {
            Object p = typesAndHook[i];
            if (p instanceof Class<?>) {
                paramTypes[i] = (Class<?>) p;
            } else if (p instanceof String) {
                paramTypes[i] = findClassIfExists((String) p, clazz.getClassLoader());
                if (paramTypes[i] == null) {
                    logD("[register] param class not found: " + p + " for " + clazz.getName() + "." + methodName);
                    return false;
                }
            } else {
                return false;
            }
        }

        Method target = findMethodExact(clazz, methodName, paramTypes);
        if (target == null) {
            logD("[register] method not found: " + clazz.getName() + "." + methodName);
            return false;
        }
        moduleInst.hook(target).setPriority(hook.priority).intercept(wrapHooker(hook));
        logD("[register] hooked " + target);
        return true;
    }

    public static boolean hookAllMethodsSilently(String className, ClassLoader cl, String methodName, MethodHook hook) {
        Class<?> clazz = findClassIfExists(className, cl);
        if (clazz == null) {
            logD("[register] class not found: " + className);
            return false;
        }
        return hookAllMethodsSilently(clazz, methodName, hook);
    }

    public static boolean hookAllMethodsSilently(Class<?> clazz, String methodName, MethodHook hook) {
        if (clazz == null || moduleInst == null || hook == null) return false;
        boolean hookedAny = false;
        for (Method m : clazz.getDeclaredMethods()) {
            if (methodName.equals(m.getName())) {
                moduleInst.hook(m).setPriority(hook.priority).intercept(wrapHooker(hook));
                logD("[register] hooked " + m);
                hookedAny = true;
            }
        }
        if (!hookedAny) {
            logD("[register] method not found: " + clazz.getName() + "." + methodName);
        }
        return hookedAny;
    }

    public static boolean hookConstructorSilently(Class<?> clazz, Class<?>[] paramTypes, MethodHook hook) {
        if (clazz == null || moduleInst == null || hook == null) return false;
        try {
            Constructor<?> ctor = clazz.getDeclaredConstructor(paramTypes);
            moduleInst.hook(ctor).setPriority(hook.priority).intercept(wrapHooker(hook));
            logD("[register] hooked " + ctor);
            return true;
        } catch (Throwable t) {
            logD("[register] constructor not found: " + clazz.getName() + " (" + t + ")");
            return false;
        }
    }

    /**
     * Finds a declared field whose type name contains the given substring.
     * Used to locate Dagger/DI objects captured inside desugared Kotlin lambdas
     * (field names are unstable, type names are not).
     */
    public static Field findFieldByTypeName(Class<?> clazz, String typeNamePart) {
        if (clazz == null || typeNamePart == null) return null;
        for (Class<?> cur = clazz; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field f : cur.getDeclaredFields()) {
                if (f.getType().getName().contains(typeNamePart)) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        return null;
    }

    public static Object getFieldValueSilently(Field f, Object obj) {
        if (f == null) return null;
        try {
            return f.get(obj);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Resolves and caches a Field along the class hierarchy, or returns null if absent. */
    public static Field resolveField(Class<?> clazz, String fieldName) {
        return findField(clazz, fieldName);
    }

    /** Resolves and caches an exact Method along the class hierarchy, or returns null if absent. */
    public static Method resolveMethod(Class<?> clazz, String methodName, Class<?>... paramTypes) {
        if (clazz == null || methodName == null) return null;
        return findMethodExact(clazz, methodName, paramTypes != null ? paramTypes : new Class<?>[0]);
    }

    private static ConcurrentHashMap<String, Field> getFieldMap(Class<?> clazz) {
        ConcurrentHashMap<String, Field> map = FIELD_CACHE.get(clazz);
        if (map == null) {
            map = new ConcurrentHashMap<String, Field>();
            ConcurrentHashMap<String, Field> prev = FIELD_CACHE.putIfAbsent(clazz, map);
            if (prev != null) map = prev;
        }
        return map;
    }

    private static ConcurrentHashMap<String, Method> getMethodMap(Class<?> clazz) {
        ConcurrentHashMap<String, Method> map = METHOD_CACHE.get(clazz);
        if (map == null) {
            map = new ConcurrentHashMap<String, Method>();
            ConcurrentHashMap<String, Method> prev = METHOD_CACHE.putIfAbsent(clazz, map);
            if (prev != null) map = prev;
        }
        return map;
    }

    private static String buildExactMethodKey(String name, Class<?>[] paramTypes) {
        if (paramTypes == null || paramTypes.length == 0) {
            return name;
        }
        StringBuilder sb = new StringBuilder(name.length() + 4 + paramTypes.length * 24);
        sb.append("E:").append(name).append('(');
        for (int i = 0; i < paramTypes.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(paramTypes[i] != null ? paramTypes[i].getName() : "null");
        }
        sb.append(')');
        return sb.toString();
    }

    private static String buildCompatMethodKey(String name, Object[] args) {
        if (args == null || args.length == 0) {
            return name;
        }
        StringBuilder sb = new StringBuilder(name.length() + 4 + args.length * 24);
        sb.append("C:").append(name).append('(');
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(args[i] != null ? args[i].getClass().getName() : "null");
        }
        sb.append(')');
        return sb.toString();
    }

    private static Method findMethodExact(Class<?> clazz, String name, Class<?>[] paramTypes) {
        if (clazz == null || name == null) return null;
        ConcurrentHashMap<String, Method> map = getMethodMap(clazz);
        String key = buildExactMethodKey(name, paramTypes);
        Method cached = map.get(key);
        if (cached != null) {
            return cached == MISSING_METHOD ? null : cached;
        }
        Method found = null;
        for (Class<?> cur = clazz; cur != null; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                found = m;
                break;
            } catch (NoSuchMethodException ignored) {
            }
        }
        map.putIfAbsent(key, found != null ? found : MISSING_METHOD);
        return found;
    }

    private static Field findField(Class<?> clazz, String fieldName) {
        if (clazz == null || fieldName == null) return null;
        ConcurrentHashMap<String, Field> map = getFieldMap(clazz);
        Field cached = map.get(fieldName);
        if (cached != null) {
            return cached == MISSING_FIELD ? null : cached;
        }
        Field found = null;
        for (Class<?> cur = clazz; cur != null; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                found = f;
                break;
            } catch (NoSuchFieldException ignored) {
            }
        }
        map.putIfAbsent(fieldName, found != null ? found : MISSING_FIELD);
        return found;
    }

    public static Object getObjectFieldSilently(Object obj, String fieldName) {
        if (obj == null) return null;
        try {
            Field f = findField(obj.getClass(), fieldName);
            return f != null ? f.get(obj) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static int getIntFieldSilently(Object obj, String fieldName, int fallback) {
        if (obj == null) return fallback;
        try {
            Field f = findField(obj.getClass(), fieldName);
            return f != null ? f.getInt(obj) : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public static void setBooleanFieldSilently(Object obj, String fieldName, boolean value) {
        if (obj == null) return;
        try {
            Field f = findField(obj.getClass(), fieldName);
            if (f != null) {
                f.setBoolean(obj, value);
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean setIntFieldSilently(Object obj, String fieldName, int value) {
        if (obj == null) return false;
        try {
            Field f = findField(obj.getClass(), fieldName);
            if (f != null) {
                f.setInt(obj, value);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static Object getStaticObjectFieldSilently(Class<?> clazz, String fieldName) {
        if (clazz == null) return null;
        try {
            Field f = findField(clazz, fieldName);
            return f != null ? f.get(null) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static Object callMethodSilently(Object obj, String methodName, Object... args) {
        if (obj == null) return null;
        try {
            Method m = findCompatibleMethod(obj.getClass(), methodName, args);
            if (m != null) {
                return m.invoke(obj, args);
            }
            logD("[call] method not found: " + obj.getClass().getName() + "." + methodName);
        } catch (Throwable t) {
            logE("callMethod failed: " + methodName, t);
        }
        return null;
    }

    /** Same as callMethodSilently but without any logging (hot-path probes). */
    public static Object callMethodQuietly(Object obj, String methodName, Object... args) {
        if (obj == null) return null;
        try {
            Method m = findCompatibleMethod(obj.getClass(), methodName, args);
            if (m != null) {
                return m.invoke(obj, args);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static Object callStaticMethodSilently(Class<?> clazz, String methodName, Object... args) {
        if (clazz == null) return null;
        try {
            Method m = findCompatibleMethod(clazz, methodName, args);
            if (m != null) {
                return m.invoke(null, args);
            }
        } catch (Throwable t) {
            logE("callStaticMethod failed: " + methodName, t);
        }
        return null;
    }

    public static Object newInstanceSilently(Class<?> clazz, Object... args) {
        if (clazz == null) return null;
        try {
            for (Constructor<?> c : clazz.getDeclaredConstructors()) {
                if (isCompatibleParams(c.getParameterTypes(), args)) {
                    c.setAccessible(true);
                    return c.newInstance(args);
                }
            }
        } catch (Throwable t) {
            logE("newInstance failed: " + clazz.getName(), t);
        }
        return null;
    }

    private static Method findCompatibleMethod(Class<?> clazz, String name, Object[] args) {
        if (clazz == null || name == null) return null;
        ConcurrentHashMap<String, Method> map = getMethodMap(clazz);
        String key = buildCompatMethodKey(name, args);
        Method cached = map.get(key);
        if (cached != null) {
            return cached == MISSING_METHOD ? null : cached;
        }
        Method found = null;
        for (Class<?> cur = clazz; cur != null && found == null; cur = cur.getSuperclass()) {
            for (Method m : cur.getDeclaredMethods()) {
                if (name.equals(m.getName()) && isCompatibleParams(m.getParameterTypes(), args)) {
                    m.setAccessible(true);
                    found = m;
                    break;
                }
            }
        }
        map.putIfAbsent(key, found != null ? found : MISSING_METHOD);
        return found;
    }

    private static boolean isCompatibleParams(Class<?>[] paramTypes, Object[] args) {
        int argLen = args == null ? 0 : args.length;
        if (paramTypes.length != argLen) return false;
        for (int i = 0; i < argLen; i++) {
            Class<?> pt = paramTypes[i];
            Object arg = args[i];
            if (arg == null) {
                if (pt.isPrimitive()) return false;
                continue;
            }
            Class<?> at = arg.getClass();
            if (pt.isPrimitive()) {
                if (!matchesPrimitive(pt, at)) return false;
            } else if (!pt.isAssignableFrom(at)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesPrimitive(Class<?> primitive, Class<?> wrapper) {
        if (primitive == int.class) return wrapper == Integer.class;
        if (primitive == boolean.class) return wrapper == Boolean.class;
        if (primitive == float.class) return wrapper == Float.class;
        if (primitive == long.class) return wrapper == Long.class;
        if (primitive == double.class) return wrapper == Double.class;
        if (primitive == byte.class) return wrapper == Byte.class;
        if (primitive == short.class) return wrapper == Short.class;
        if (primitive == char.class) return wrapper == Character.class;
        return false;
    }
}
