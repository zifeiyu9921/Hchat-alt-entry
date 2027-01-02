package h.Hchat.hooks.items.hchatextra

private var checks = 0
private fun same(expected: Any?, actual: Any?) {
    check(expected == actual) { "Expected <$expected>, got <$actual>" }
    checks++
}
private fun card(type: Int) = "<msg><appmsg><type>$type</type></appmsg></msg>"
fun main() {
    // Signed gift encodings must not be discarded by positive-only normalization.
    for (type in listOf(-2130706383, -2113929167)) same("送礼物", MessageTypeLabels.label(type, ""))
    for (sub in listOf(115, 124)) same("送礼物", MessageTypeLabels.label(49, card(sub)))
    same("直播抽奖礼物", MessageTypeLabels.label(-2080374735, ""))
    same("小店客服动态卡片", MessageTypeLabels.label(-2097151951, ""))
    same("微视视频", MessageTypeLabels.label(687865905, ""))
    same("视频号名片", MessageTypeLabels.label(771751985, ""))
    same("视频号视频", MessageTypeLabels.label(754974769, ""))
    same("视频号直播", MessageTypeLabels.label(973078577, ""))
    same("文件", MessageTypeLabels.label(1090519089, ""))
    same("红包", MessageTypeLabels.label(503316529, ""))
    same("拍一拍", MessageTypeLabels.label(889192497, ""))
    same("拍一拍", MessageTypeLabels.label(922746929, ""))
    same("模板通知", MessageTypeLabels.label(318767153, ""))
    same("小程序通知", MessageTypeLabels.label(872415281, ""))
    for (type in listOf(10000, 10002, 570425393, 64, 603979825, 268445456, 268445458, 285222674)) {
        same("系统消息", MessageTypeLabels.label(type, "群主已开启入群验证"))
    }
    same("撤回消息", MessageTypeLabels.label(10002, "<sysmsg type=\"revokemsg\"><revokemsg/></sysmsg>"))
    same("系统消息", MessageTypeLabels.label(10000, "请勿使用拍一拍"))
    same("文字", MessageTypeLabels.label(1, card(115)))
    same("图片", MessageTypeLabels.label(33, card(115)))
    same("系统消息（future_notice）", MessageTypeLabels.label(10002, "<sysmsg type=\"future_notice\"/>"))

    // Outer type wins over embedded record, reply and CDATA payloads.
    val nested = "<msg><appmsg><recorditem><appmsg><type>115</type></appmsg></recorditem><type>19</type></appmsg></msg>"
    same(19, MessageTypeLabels.appType(nested))
    same("聊天记录", MessageTypeLabels.label(49, nested))
    same(57, MessageTypeLabels.appType("<appmsg><type>57</type><refermsg>${card(115)}</refermsg></appmsg>"))
    same(null, MessageTypeLabels.appType("<msg><appmsg><refermsg><appmsg><type>115</type></appmsg></refermsg></appmsg></msg>"))
    same(19, MessageTypeLabels.appType("<appmsg><recorditem><![CDATA[${card(115)}]]></recorditem><type>19</type></appmsg>"))
    same(115, MessageTypeLabels.appType("wxid_example:\n${card(115)}"))
    same(null, MessageTypeLabels.appType("<appmsg><type>not-a-number</type></appmsg>"))
    same(null, MessageTypeLabels.appType("<!DOCTYPE appmsg [<!ENTITY x '115'>]><appmsg><type>&x;</type></appmsg>"))
    same(null, MessageTypeLabels.appType(" ".repeat(512 * 1024) + card(115)))
    same(null, MessageTypeLabels.appType("<msg>" + "<nested>".repeat(65) + "<appmsg><type>115</type></appmsg>"))
    same(null, MessageTypeLabels.appType("<msg><appmsg><type>"))
    same("送礼物", MessageTypeLabels.label(49, card(115), "not xml"))
    same("卡片（子类型 9001，类型 49）", MessageTypeLabels.label(49, card(9001)))
    same("消息（类型 -77）", MessageTypeLabels.label(-77, card(115)))
    same("卡片（子类型 2003，类型 536936497）", MessageTypeLabels.label(536936497, ""))
    same("卡片（子类型 48，类型 738197553）", MessageTypeLabels.label(738197553, ""))

    // Identical integers in record and normal messages must use their own namespaces.
    same("语音", MessageTypeLabels.recordLabel(3))
    same("图片", MessageTypeLabels.label(3, ""))
    same("聊天记录/笔记", MessageTypeLabels.recordLabel(17))
    same("小程序", MessageTypeLabels.recordLabel(19))
    same("聊天记录", MessageTypeLabels.label(49, card(19)))
    same("名片", MessageTypeLabels.recordLabel(16))
    same("文件", MessageTypeLabels.recordLabel(10130))
    same("图文号名片", MessageTypeLabels.recordLabel(10132))
    same("小店橱窗", MessageTypeLabels.recordLabel(34))
    same("直播主题", MessageTypeLabels.recordLabel(40))
    same("视频号话题", MessageTypeLabels.recordLabel(27))
    same("记录消息（类型 115）", MessageTypeLabels.recordLabel(115))
    same("记录消息（类型 -1）", MessageTypeLabels.recordLabel(-1))
    same("记录消息（类型 9999）", MessageTypeLabels.recordLabel(9999))
    // Native system rows and both standalone date separators already own their labels.
    for (type in listOf(10000, 10002, 570425393, 64, 603979825, 889192497, 922746929,
        268445456, 268445458, 285222674, 1077936177, 52, -1879048188)) {
        same(false, MessageDetailsVisibility.shouldShow(type))
    }
    for (type in listOf(50, 53, 1000052, 1000053)) {
        same(true, MessageDetailsVisibility.shouldShow(type))
    }
    same("通话消息", MessageTypeLabels.label(50, ""))
    same("通话消息", MessageTypeLabels.label(53, ""))
    same("语音通话", MessageTypeLabels.label(1000052, ""))
    same("视频通话", MessageTypeLabels.label(1000053, ""))
    for (type in listOf(-1879048191, -1879048190)) {
        same(true, MessageDetailsVisibility.shouldShow(type))
        same("语音提醒", MessageTypeLabels.label(type, ""))
    }
    same(true, MessageDetailsVisibility.shouldShow(-1879048189))
    same("语音提醒确认", MessageTypeLabels.label(-1879048189, ""))
    // Retain ordinary messages, high-bit cards, signed gift cards and unknown types.
    for (type in listOf(1, 3, 13, 23, 33, 39, 34, 37, 40, 42, 43, 47, 48, 49, 62, 66, 67,
        436207665, 469762097, 503316529, 419430449, 553648177, 822083633, 974127153,
        754974769, 1090519089, -2130706383, -2113929167, 51, 9001, -77)) {
        same(true, MessageDetailsVisibility.shouldShow(type))
    }
    // Text mentioning an invitation, call, pat or recall remains ordinary text.
    same(true, MessageDetailsVisibility.shouldShow(1))
    println("MessageTypeLabels: $checks assertions passed")
}
