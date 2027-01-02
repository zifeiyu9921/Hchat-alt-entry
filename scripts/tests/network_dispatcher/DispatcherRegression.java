package h.Hchat.hooks.api.net;

import h.Hchat.hooks.core.HookRegistry;
import java.util.List;

public final class DispatcherRegression {
    public static class Scene {
        // 旧兜底会扫描候选类的静态字段，错误地缓存这个请求实例的 accept 方法。
        public static final Scene previous = new Scene();
        static int wrongCalls;
        public int getType() { return 1; }
        public boolean accept(Scene other) { wrongCalls++; return false; }
        public boolean acceptConcurrent(Scene other) { wrongCalls++; return false; }
    }

    public static final class Unrelated {
        public boolean g(Scene request) { throw new AssertionError("误调用同签名方法"); }
    }

    public static final class Queue {
        int submissions;
        boolean reject, fail;
        public boolean g(Scene request) { return h(request, 0); }
        public boolean h(Scene request, int delay) {
            submissions++;
            if (fail) throw new IllegalStateException("after submission");
            return !reject;
        }
        public void onSceneEnd(int type, int code, String message, Scene request) {}
    }

    public static final class Kernel {
        static Queue current;
        public static Queue queue() { return current; }
    }

    public static final class FieldQueue {
        public static FieldQueue current;
        int submissions;
        int result;
        public int send(Scene request) { submissions++; return result; }
        public void onSceneEnd(int type, int code, String message, Scene request) {}
    }

    private static int checks;
    private static void check(boolean value, String label) {
        checks++;
        if (!value) throw new AssertionError(label);
    }

    public static void main(String[] args) throws Throwable {
        Scene request = new Scene();
        HookRegistry registry = HookRegistry.get();
        WeChatNetworkDispatcher dispatcher = new WeChatNetworkDispatcher(null);
        dispatcher.hookNetworkQueue(Scene.class, List.of(Unrelated.class, Queue.class), Kernel.class);
        check(!dispatcher.send(request), "队列未就绪时返回失败");
        check(Scene.wrongCalls == 0 && !dispatcher.isReady(), "请求对象的 accept 不能充当队列入口");
        check(registry.size() == 0, "存在内核 getter 时无需捕获 Hook");

        Queue first = new Queue();
        Kernel.current = first;
        check(dispatcher.send(request) && first.submissions == 1, "内核就绪后下一次调用恢复");
        Kernel.current = null;
        check(!dispatcher.send(request) && first.submissions == 1, "内核重建时禁止复用旧队列");
        Queue next = new Queue();
        Kernel.current = next;
        check(dispatcher.send(request) && first.submissions == 1 && next.submissions == 1, "切换到新队列");
        next.reject = true;
        check(!dispatcher.send(request) && next.submissions == 2, "拒绝入队只调用一次");
        next.reject = false;
        next.fail = true;
        check(!dispatcher.send(request) && next.submissions == 3, "提交后抛异常只调用一次");

        WeChatNetworkDispatcher fallback = new WeChatNetworkDispatcher(null);
        fallback.hookNetworkQueue(Queue.class);
        check(registry.size() == 2, "静态入口缺失时等待队列实例");
        Queue captured = new Queue();
        Object result = registry.fire(Queue.class.getMethod("g", Scene.class), captured, request);
        check(Boolean.TRUE.equals(result) && captured.submissions == 1, "捕获时保留原调用");
        check(registry.size() == 0 && fallback.activeHookCount() == 0, "捕获成功后解绑全部入口");
        check(fallback.send(request) && captured.submissions == 2, "后续提交使用已捕获实例");
        fallback.releaseHooks();
        check(!fallback.isReady(), "销毁后释放已捕获实例");

        fallback.hookNetworkQueue(FieldQueue.class);
        FieldQueue initial = new FieldQueue();
        registry.fire(FieldQueue.class.getMethod("send", Scene.class), initial, request);
        FieldQueue.current = new FieldQueue();
        check(fallback.send(request) && FieldQueue.current.submissions == 1, "静态字段接管并接受返回零");
        FieldQueue.current.result = -1;
        check(!fallback.send(request) && FieldQueue.current.submissions == 2, "负数返回值表示拒绝入队");
        FieldQueue.current = null;
        check(!fallback.send(request) && initial.submissions == 1, "静态字段清空时不复用早期捕获值");
        System.out.println("网络发包器回归通过，断言=" + checks);
    }
}
