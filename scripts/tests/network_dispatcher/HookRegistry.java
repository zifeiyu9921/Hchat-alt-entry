package h.Hchat.hooks.core;

import io.github.libxposed.api.XposedInterface.*;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class HookRegistry {
    private static final HookRegistry INSTANCE = new HookRegistry();
    private final Map<Method, Hooker> hooks = new HashMap<>();
    public static HookRegistry get() { return INSTANCE; }
    public long installationGeneration() { return 1; }
    public boolean isInstallationGenerationActive(long generation) { return generation == 1; }
    public int size() { return hooks.size(); }

    public HookHandle intercept(Method method, String id, Hooker hooker) {
        hooks.put(method, hooker);
        return new HookHandle() {
            public String getId() { return id; }
            public Method getExecutable() { return method; }
            public HookHandle replaceHook(Hooker next) { throw new UnsupportedOperationException(); }
            public void unhook() { hooks.remove(method); }
        };
    }

    public void unhook(HookHandle handle) { handle.unhook(); }

    public Object fire(Method method, Object receiver, Object request) throws Throwable {
        return hooks.get(method).intercept(new Chain() {
            public Method getExecutable() { return method; }
            public Object getThisObject() { return receiver; }
            public List<Object> getArgs() { return List.of(request); }
            public Object proceed() throws Throwable { return method.invoke(receiver, request); }
            public Object proceed(Object[] args) throws Throwable { return method.invoke(receiver, args); }
        });
    }
}
