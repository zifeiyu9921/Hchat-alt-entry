package h.Hchat.hooks.items.payment.detect;

import h.Hchat.hooks.api.message.WeChatMessageParseApi;
import h.Hchat.hooks.api.model.WeChatMessage;
import h.Hchat.hooks.api.model.WeChatParsedMessage;
import h.Hchat.hooks.items.payment.transfer.TransferMessageInfo;
import h.Hchat.hooks.items.payment.transfer.TransferMessageParser;
import java.util.Objects;

public final class MessageParserRegression {
    private static int checks;
    private static final WeChatMessageParseApi parser = new WeChatMessageParseApi();

    private static final class AddMsg {
        public String e = "room@chatroom", f = "self", h;
        public int g = 49;
    }

    public static void main(String[] args) {
        String nativeUrl = "weixin://weixinunionhongbao/receive?msgtype=1&sendid=union";
        String xml = "<msg><nativeurl><![CDATA[" + nativeUrl + "]]></nativeurl></msg>";
        String observed = parser.getXmlParamByTag(xml, "nativeurl");
        equal(nativeUrl, observed, "消息观察层必须剥离 CDATA 包装");
        equal(true, RedPacketParser.isUnionLuckyMoney(xml, "friend", observed), "观察结果能正确进入企业分支");
        equal("union", RedPacketParser.getNativeUrlParam(observed, "sendid"), "发送标识不包含 CDATA 结尾");
        String escaped = "<nativeurl>" + nativeUrl.replace("&", "&amp;") + "</nativeurl>";
        equal(nativeUrl, parser.getXmlParamByTag(escaped, "nativeurl"), "消息观察层解码 XML 实体");
        equal("第一行\n第二行", parser.getXmlParamByTag("<wishing><![CDATA[第一行\n第二行]]></wishing>", "wishing"), "消息观察层保留多行正文");
        String normal = "weixin://wxpay/c2cbizmessagehandler/receivehongbao?sendid=sample";
        String payment = "<wcpayinfo><nativeurl>\n<![CDATA[" + normal + "]]></nativeurl></wcpayinfo>";
        String packet = "<msg><appmsg appid=\"\"><title/><type>2001</type>" + payment + "</appmsg></msg>";
        checkMessage(packet, true, normal, "群聊普通红包");
        checkMessage(xml, true, nativeUrl, "精简企业红包");
        checkMessage("<appmsg><wcpayinfo>" + escaped + "</wcpayinfo></appmsg>", true, nativeUrl, "缺少类型的企业红包");
        checkMessage("<appmsg>" + payment + "</appmsg>", true, normal, "缺少类型的普通红包");
        checkMessage("<appmsg><type>2001</type></appmsg>", true, "", "缺少领取地址的真实红包");
        checkMessage("<appmsg><type>57</type><refermsg>" + packet + "</refermsg></appmsg>", false, "", "引用红包");
        checkMessage("<appmsg><refermsg>" + packet + "</refermsg><type>57</type></appmsg>", false, "", "先出现引用消息");
        checkMessage("<appmsg><recorditem>" + packet + "</recorditem></appmsg>", false, "", "缺少类型的合并记录");
        checkMessage("<msg><appmsg><type>5</type></appmsg></msg>" + packet, false, "", "正文末尾附带另一条消息");
        checkMessage("<appmsg><title><![CDATA[<type>2001</type><nativeurl>" + normal
                + "</nativeurl>]]></title><type>5</type></appmsg>", false, "", "网页中的伪标签");
        checkMessage("<appmsg><type>5</type><url>https://example.com/hongbao/</url></appmsg>", false, "", "网页链接");
        checkMessage("<appmsg><type>2000</type>" + payment + "</appmsg>", false, normal, "转账类型优先");
        checkMessage("<appmsg><!--" + packet + "--><type>2001</type><wcpayinfo>" + escaped
                + "</wcpayinfo></appmsg>", true, nativeUrl, "忽略注释中的嵌套红包");
        checkMessage("<appmsg><type>2001</type><refermsg>" + packet + "</refermsg><wcpayinfo>"
                + escaped + "</wcpayinfo></appmsg>", true, nativeUrl, "只读取当前红包的领取链接");
        checkMessage("<appmsg><nativeurl>weixin://other?memo=hongbao</nativeurl></appmsg>", false,
                "weixin://other?memo=hongbao", "链接参数中的文字");
        checkMessage("分享链接 " + normal, false, "", "纯文本消息");
        checkOuterType(packet, 1, false, "", "文字粘贴红包 XML");
        checkOuterType(packet, 436207665, true, normal, "扩展红包消息类型");
        checkTransfers();
        System.out.println("消息观察解析回归通过：" + checks + " 项");
    }

    private static void checkMessage(String xml, boolean redPacket, String url, String label) {
        equal(redPacket, parser.containsRedPacketMarker(xml), label + " 解析API");
        checkOuterType(xml, 49, redPacket, url, label);
    }

    private static void checkOuterType(String xml, int type, boolean redPacket, String url, String label) {
        AddMsg input = new AddMsg();
        input.g = type;
        input.h = "sender:\n" + xml;
        WeChatParsedMessage parsed = parser.parseAddMsg(input, "self");
        WeChatMessage stored = new WeChatMessage(1, 2, input.g, 0, 0, 0, input.e, input.h, "", "", "", 0);
        equal(redPacket, parsed.redPacketMessage, label + " AddMsg");
        equal(redPacket, stored.isRedPacket(), label + " 消息模型");
        equal(url, parsed.nativeUrl, label + " AddMsg 地址");
        equal(url, stored.nativeUrl(), label + " 消息模型地址");
    }

    private static void checkTransfers() {
        String fields = "<wcpayinfo><transcationid>txn</transcationid><transferid>current</transferid>"
                + "<payer_username>friend</payer_username><feedesc>￥0.29</feedesc></wcpayinfo>";
        String nested = "<refermsg><appmsg><type>2000</type>" + fields.replace("current", "old")
                + "</appmsg></refermsg>";
        String quote = "<appmsg>" + nested + "<type>57</type></appmsg>";
        WeChatMessage quoted = message(49, quote);
        equal(57, quoted.appMsgType(), "引用原消息先出现时取当前消息类型");
        equal(false, quoted.isTransfer(), "引用转账");
        equal(null, quoted.getTransferMsg(), "引用转账不暴露原单号");
        equal(null, TransferMessageParser.INSTANCE.parse(quote, "friend"), "引用转账不触发收款");
        String transfer = "<appmsg><type>2000</type>" + nested + fields + "</appmsg>";
        equal(false, message(1, transfer).isTransfer(), "文字粘贴转账 XML");
        equal("current", message(419430449, transfer).getTransferMsg().transId, "扩展转账类型取当前单号");
        equal(true, message(49, fields).isTransfer(), "兼容无 type 的转账");
        TransferMessageInfo info = TransferMessageParser.INSTANCE.parse(transfer, "friend");
        equal("current", info.getTransId(), "收款时使用当前单号");
        equal(29, info.getTotalFee(), "金额精确到分");
        equal(null, TransferMessageParser.INSTANCE.parse(transfer.replace("<transferid>current</transferid>", ""),
                "friend"), "当前单号不全时不可借用引用内容");
        equal(null, TransferMessageParser.INSTANCE.parse(transfer.replace("2000", "2001"), "friend"),
                "红包不可触发收款");
    }

    private static WeChatMessage message(int type, String xml) {
        return WeChatMessage.fromTransient("room@chatroom", "friend", xml, 0, false, type, 1);
    }

    private static void equal(Object expected, Object actual, String name) {
        checks++;
        if (!Objects.equals(expected, actual)) throw new AssertionError(name + ": expected=" + expected + " actual=" + actual);
    }
}
