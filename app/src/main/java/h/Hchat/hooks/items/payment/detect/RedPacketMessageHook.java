package h.Hchat.hooks.items.payment.detect;

import h.Hchat.hooks.core.MethodHook;
import android.text.TextUtils;

import h.Hchat.dexkit.DexFinder;
import h.Hchat.hooks.api.core.WeChatApis;
import h.Hchat.hooks.api.message.WeChatMessageParseApi;
import h.Hchat.hooks.api.model.WeChatParsedMessage;
import h.Hchat.hooks.core.HookRegistry;
import h.Hchat.hooks.items.messageblock.MessageBlockRuntime;
import h.Hchat.hooks.items.payment.core.RedPacketSettings;
import h.Hchat.utils.KavaReflector;
import h.Hchat.utils.XmlValueReader;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;


/**
 * AddMsg 消息预监听。
 * 负责从微信 AddMsg 对象中识别红包消息，并把识别结果回调给业务层。
 */
public class RedPacketMessageHook {
    public interface Logger {
        void log(String message);
    }

    public interface LoginProvider {
        String getLoginWxid();
    }

    public interface RedPacketDetectedCallback {
        void onDetected(String source, String xml, String sender, String talker,
                        String nativeUrl, String exclusiveRecvUser);
    }

    private final DexFinder dexFinder;
    private final RedPacketSettings settings;
    private final WeChatMessageParseApi parser;
    private final LoginProvider loginProvider;
    private final RedPacketDetectedCallback callback;
    private final Logger logger;
    private boolean hooked = false;

    public RedPacketMessageHook(
            DexFinder dexFinder,
            RedPacketSettings settings,
            LoginProvider loginProvider,
            RedPacketDetectedCallback callback,
            Logger logger
    ) {
        this.dexFinder = dexFinder;
        this.settings = settings;
        WeChatMessageParseApi shared = WeChatApis.messageParser();
        this.parser = shared != null ? shared : new WeChatMessageParseApi();
        this.loginProvider = loginProvider;
        this.callback = callback;
        this.logger = logger;
    }

    public void hook() {
        if (hooked) return;
        if (dexFinder.addMsgClasses.isEmpty()) {
            log("AddMsg类未找到，跳过");
            return;
        }

        int count = 0;
        for (Class<?> clazz : dexFinder.addMsgClasses) {
            for (Method method : KavaReflector.declaredMethods(clazz)) {
                Class<?>[] parameterTypes = method.getParameterTypes();
                if (parameterTypes == null || parameterTypes.length == 0) continue;

                final List<Integer> addMsgArgIndexes = new ArrayList<>();
                for (int i = 0; i < parameterTypes.length; i++) {
                    if (parser.isLikelyAddMsgClass(parameterTypes[i])) {
                        addMsgArgIndexes.add(i);
                    }
                }
                if (addMsgArgIndexes.isEmpty()) continue;

                HookRegistry.get().hook(method, new MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.args == null) return;
                        for (int index : addMsgArgIndexes) {
                            if (index >= 0 && index < param.args.length && param.args[index] != null) {
                                handleAddMsgBeforeDb(param.args[index]);
                            }
                        }
                    }
                });
                count++;
            }
        }

        hooked = count > 0;
        log("AddMsg Hook: " + count);
    }

    private void handleAddMsgBeforeDb(Object addMsg) {
        if (!settings.getBoolean(RedPacketSettings.KEY_ENABLE, false)) return;
        if (addMsg == null) return;

        try {
            if (!parser.findAddMsgContent(addMsg).contains("<nativeurl")) return;
            String my = loginProvider != null ? loginProvider.getLoginWxid() : "";
            WeChatParsedMessage parsed = parser.parseAddMsg(addMsg, my);
            if (parsed == null || !parsed.redPacketMessage || parsed.nativeUrl.isEmpty()
                    || MessageBlockRuntime.shouldSuppress(parsed)) return;
            String sender = XmlValueReader.getAppMsgValue(parsed.xml, "fromusername");
            if (TextUtils.isEmpty(sender)) sender = parsed.sender;
            if (callback != null) {
                callback.onDetected("AddMsg", parsed.xml, RedPacketParser.normalizeUsername(sender),
                        parsed.talker, parsed.nativeUrl, parsed.exclusiveRecvUser);
            }
        } catch (Throwable e) {
            log("ERROR handleAddMsg: " + e.getMessage());
        }
    }

    private void log(String message) {
        if (logger != null) logger.log(message);
    }
}
