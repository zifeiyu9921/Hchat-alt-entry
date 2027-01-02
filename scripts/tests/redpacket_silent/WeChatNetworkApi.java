package h.Hchat.hooks.api.net;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public final class WeChatNetworkApi {
    public final List<Object> attempts = new ArrayList<>();
    public final ArrayDeque<Boolean> results = new ArrayDeque<>();
    public Consumer<Object> onAccepted;
    public boolean sendRequest(Object request) {
        attempts.add(request);
        boolean accepted = results.isEmpty() || results.removeFirst();
        if (accepted && onAccepted != null) onAccepted.accept(request);
        return accepted;
    }
}
