package h.Hchat.hooks.items.hchatextra

/** Only controls Hchat's extra label; native message rows and time separators remain intact. */
internal object MessageDetailsVisibility {
    fun shouldShow(type: Int): Boolean = when (type) {
        // 微信也把 -1879048191 归为系统类型，但它是有独立正文的语音提醒气泡。
        10000, 10002, 570425393, 64, 603979825,
        889192497, 922746929, 268445456, 268445458,
        285222674, 1077936177 -> false
        // 两种日期分隔行都只包含微信自己的时间控件。
        52, -1879048188 -> false
        else -> true
    }
}
