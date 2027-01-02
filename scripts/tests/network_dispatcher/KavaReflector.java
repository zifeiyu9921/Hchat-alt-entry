package h.Hchat.utils;

import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

public final class KavaReflector {
    public static List<Method> declaredMethods(Class<?> type) { return List.of(type.getDeclaredMethods()); }
    public static List<Field> declaredFields(Class<?> type) { return List.of(type.getDeclaredFields()); }
    public static boolean isStatic(Member member) { return Modifier.isStatic(member.getModifiers()); }
    public static boolean isAbstract(Method method) { return Modifier.isAbstract(method.getModifiers()); }

    public static Method findMethodRecursive(Class<?> type, String name, Class<?>... args) {
        try { return type.getMethod(name, args); }
        catch (NoSuchMethodException missing) { return null; }
    }

    public static Object readField(Field field, Object receiver) {
        try { return field.get(receiver); }
        catch (IllegalAccessException error) { throw new AssertionError(error); }
    }

    public static Object invoke(Method method, Object receiver, Object... args) {
        try { return invokeOrThrow(method, receiver, args); }
        catch (ReflectiveOperationException error) { return null; }
    }

    public static Object invokeOrThrow(Method method, Object receiver, Object... args)
            throws ReflectiveOperationException {
        return method.invoke(receiver, args);
    }
}
