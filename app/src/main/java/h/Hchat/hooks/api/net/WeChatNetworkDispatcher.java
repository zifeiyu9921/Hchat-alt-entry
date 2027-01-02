package h.Hchat.hooks.api.net;

import android.os.Handler;
import android.os.Looper;

import h.Hchat.hooks.core.HookRegistry;
import h.Hchat.utils.KavaReflector;
import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;


/**
 * 微信网络发包器缓存与发包封装。
 * 优先直接通过 MMKernel 静态方法或静态字段获取官方 NetSceneQueue 单例（零网络 Hook）；
 * 静态入口缺失时仅捕获已验证的队列实例，拿到实例后解绑。
 */
public class WeChatNetworkDispatcher {
    public interface Logger {
        void log(String message);
    }

    private final Logger logger;
    private volatile QueueTarget target;
    private Class<?> kernelClass;
    private final Map<Method, XposedInterface.HookHandle> activeHookHandles = new ConcurrentHashMap<>();
    private final Object hookLock = new Object();
    private volatile long hookGeneration = -1L;

    public WeChatNetworkDispatcher(Logger logger) {
        this.logger = logger;
    }

    public void hookNetworkQueue(Class<?> netQueueClass) {
        hookNetworkQueue(netQueueClass, Collections.emptyList(), null);
    }

    public void hookNetworkQueue(Class<?> netQueueClass, List<Class<?>> candidates) {
        hookNetworkQueue(netQueueClass, candidates, null);
    }

    public synchronized void hookNetworkQueue(Class<?> netQueueClass,
                                              List<Class<?>> candidates,
                                              Class<?> mmKernelClass) {
        if (mmKernelClass != null) kernelClass = mmKernelClass;
        LinkedHashSet<Class<?>> classes = new LinkedHashSet<>();
        if (netQueueClass != null) classes.add(netQueueClass);
        if (candidates != null) classes.addAll(candidates);
        classes.remove(null);

        for (Class<?> candidate : classes) {
            Method send = findSendMethod(candidate);
            if (send == null) continue;
            List<Method> getters = findQueueGetters(candidate, classes);
            QueueTarget previous = target;
            if (previous != null && previous.send.equals(send) && previous.getters.equals(getters)
                    && (!getters.isEmpty() || previous.instance() != null || !activeHookHandles.isEmpty())) {
                return;
            }
            releaseCaptureHooks();
            QueueTarget next = new QueueTarget(send, getters);
            target = next;
            // getter 存在但内核尚未就绪时，留给业务下次调用重新获取。
            if (getters.isEmpty() && next.instance() == null) installOneShotCaptureHooks(next);
            return;
        }
        if (target == null) log("网络队列未找到有效发包入口，候选数=" + classes.size());
    }

    public synchronized void releaseHooks() {
        target = null;
        kernelClass = null;
        releaseCaptureHooks();
    }

    public boolean send(Object request) {
        return send(request, null);
    }

    Object currentQueue() {
        QueueTarget current = target;
        return current != null ? current.instance() : null;
    }

    // 注册监听和入队必须使用同一实例，内核重建时交给调用方结束本次请求。
    boolean send(Object request, Object expectedQueue) {
        if (request instanceof Object[] && ((Object[]) request).length == 1) {
            request = ((Object[]) request)[0];
        }
        if (request == null) return false;
        QueueTarget current = target;
        if (current == null || !current.requestType.isInstance(request)) {
            log("sendNetworkRequest 失败: " + (current == null ? "未定位队列" : "请求类型不匹配")
                    + " request=" + request.getClass().getName()
                    + " method=" + (current == null ? "无" : current.send));
            return false;
        }
        Method method = current.send;
        Object queue = current.instance();
        if (expectedQueue != null && queue != expectedQueue) return false;
        if (queue == null) {
            log("sendNetworkRequest 失败: 队列未就绪 request=" + request.getClass().getName()
                    + " method=" + method);
            return false;
        }
        // 入队函数可能在产生副作用后抛异常。一次业务调用只提交一次，由调用方管理重试。
        try {
            Object result = method.getParameterCount() == 2
                    ? KavaReflector.invokeOrThrow(method, queue, request, 0)
                    : KavaReflector.invokeOrThrow(method, queue, request);
            if (Boolean.TRUE.equals(result) || (result instanceof Number && ((Number) result).intValue() >= 0)) {
                return true;
            }
            log("sendNetworkRequest 失败: 入队返回=" + result + " request=" + request.getClass().getName()
                    + " method=" + method);
        } catch (Throwable error) {
            Throwable cause = error.getCause() != null ? error.getCause() : error;
            log("sendNetworkRequest 异常: " + cause.getClass().getName()
                    + " request=" + request.getClass().getName() + " method=" + method);
        }
        return false;
    }

    public boolean isReady() {
        return currentQueue() != null;
    }

    public boolean hasDispatcherInstance() {
        return isReady();
    }

    public boolean hasDispatcherMethod() {
        return isReady();
    }

    public int activeHookCount() {
        return activeHookHandles.size();
    }

    // 只缓存同一队列的入口。微信切换账号或重建内核后，发送时获取当前实例。
    private static final class QueueTarget {
        final Method send;
        final Class<?> requestType;
        final List<Method> getters;
        final List<Field> fields = new ArrayList<>();
        volatile Object captured;

        QueueTarget(Method send, List<Method> getters) {
            this.send = send;
            this.requestType = send.getParameterTypes()[0];
            this.getters = getters;
            if (!getters.isEmpty()) return;
            Class<?> queue = send.getDeclaringClass();
            for (Field field : KavaReflector.declaredFields(queue)) {
                if (KavaReflector.isStatic(field) && queue.isAssignableFrom(field.getType())) fields.add(field);
            }
        }

        Object instance() {
            for (Method getter : getters) {
                Object value = KavaReflector.invoke(getter, null);
                if (value != null) return value;
            }
            for (Field field : fields) {
                Object value = KavaReflector.readField(field, (Object) null);
                if (value != null) {
                    // 一旦静态字段接管，内核重建期间也不能再回退到此前捕获的旧实例。
                    captured = null;
                    return value;
                }
            }
            return captured;
        }
    }

    private List<Method> findQueueGetters(Class<?> queue, LinkedHashSet<Class<?>> candidates) {
        List<Method> getters = new ArrayList<>();
        if (kernelClass != null) {
            collectGetters(kernelClass, queue, getters);
            if (!getters.isEmpty()) return getters;
        }
        for (Class<?> owner : candidates) {
            if (owner != kernelClass) collectGetters(owner, queue, getters);
        }
        return getters;
    }

    private void collectGetters(Class<?> owner, Class<?> queue, List<Method> getters) {
        for (Method method : KavaReflector.declaredMethods(owner)) {
            if (KavaReflector.isStatic(method) && method.getParameterCount() == 0
                    && queue.isAssignableFrom(method.getReturnType())) {
                getters.add(method);
            }
        }
    }

    // NetSceneBase.accept/acceptConcurrent 也满足 boolean(Scene)，队列还必须有配对的回调。
    private Method findSendMethod(Class<?> owner) {
        if (owner.isInterface()) return null;
        Method best = null;
        for (Method method : KavaReflector.declaredMethods(owner)) {
            if (!isQueueSendMethod(method)) continue;
            if (best == null || priority(method) > priority(best)) best = method;
        }
        return best;
    }

    private int priority(Method method) {
        Class<?> result = method.getReturnType();
        int score = (result == boolean.class || result == Boolean.class) ? 2 : 0;
        return score + (method.getParameterCount() == 1 ? 1 : 0);
    }

    private boolean isQueueSendMethod(Method method) {
        if (KavaReflector.isStatic(method) || KavaReflector.isAbstract(method)) return false;
        Class<?> result = method.getReturnType();
        if (result != boolean.class && result != Boolean.class && result != int.class && result != Integer.class) {
            return false;
        }
        String name = method.getName();
        if ("accept".equals(name) || "acceptConcurrent".equals(name) || "cancel".equals(name) || "d".equals(name)) {
            return false;
        }
        Class<?>[] args = method.getParameterTypes();
        if (args.length != 1 && !(args.length == 2 && args[1] == int.class)) return false;
        Class<?> scene = args[0];
        Class<?> owner = method.getDeclaringClass();
        if (scene.isPrimitive() || scene.isAssignableFrom(owner)) return false;
        Method getType = KavaReflector.findMethodRecursive(scene, "getType");
        if (getType == null || KavaReflector.isStatic(getType) || getType.getReturnType() != int.class) return false;
        Method callback = KavaReflector.findMethodRecursive(owner, "onSceneEnd",
                int.class, int.class, String.class, scene);
        return callback != null && callback.getReturnType() == void.class
                && !KavaReflector.isStatic(callback) && !KavaReflector.isAbstract(callback);
    }

    private void installOneShotCaptureHooks(QueueTarget current) {
        Class<?> targetQueueClass = current.send.getDeclaringClass();
        synchronized (hookLock) {
            HookRegistry registry = HookRegistry.get();
            hookGeneration = registry.installationGeneration();
            int hooked = 0;
            for (Method method : KavaReflector.declaredMethods(targetQueueClass)) {
                if (!isQueueSendMethod(method) || method.getParameterTypes()[0] != current.requestType) {
                    continue;
                }
                try {
                    String hookId = "wechat.network_dispatcher."
                            + targetQueueClass.getName() + "." + method.getName();
                    XposedInterface.HookHandle handle = registry.intercept(method, hookId, chain -> {
                        if (current == target && current.captured == null) {
                            Object instance = chain.getThisObject();
                            if (targetQueueClass.isInstance(instance)) {
                                current.captured = instance;
                                scheduleReleaseCaptureHooks(current);
                            }
                        }
                        return chain.proceed();
                    });
                    activeHookHandles.put(method, handle);
                    hooked++;
                } catch (Throwable hookError) {
                    log("网络队列兜底Hook失败: " + method.toGenericString() + " " + hookError.getMessage());
                }
            }
            if (hooked == 0 && activeHookHandles.isEmpty()) {
                log("网络队列无合适兜底发包方法可Hook: " + targetQueueClass.getName());
            } else if (hooked > 0) {
                log("网络队列单次兜底Hook: class=" + targetQueueClass.getName() + " methods=" + hooked);
            }
        }
    }

    private void scheduleReleaseCaptureHooks(QueueTarget current) {
        Runnable release = () -> {
            synchronized (hookLock) {
                if (current == target) releaseCaptureHooks();
            }
        };
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null && new Handler(mainLooper).post(release)) return;
        } catch (Throwable ignored) {
        }
        release.run();
    }

    private void releaseCaptureHooks() {
        synchronized (hookLock) {
            if (activeHookHandles.isEmpty()) return;
            HookRegistry registry = HookRegistry.get();
            boolean generationActive = hookGeneration >= 0L
                    && registry.isInstallationGenerationActive(hookGeneration);
            List<Map.Entry<Method, XposedInterface.HookHandle>> entries =
                    new ArrayList<>(activeHookHandles.entrySet());
            activeHookHandles.clear();
            if (!generationActive) return;
            for (Map.Entry<Method, XposedInterface.HookHandle> entry : entries) {
                try {
                    registry.unhook(entry.getValue());
                } catch (Throwable error) {
                    log("网络队列兜底Hook解绑失败: " + entry.getKey() + " " + error.getMessage());
                }
            }
        }
    }

    private void log(String message) {
        if (logger != null) logger.log(message);
    }
}
