package h.Hchat.hooks.items.payment.transfer

import h.Hchat.utils.XmlValueReader

data class TransferMessageInfo(
    val transactionId: String,
    val transId: String,
    val payerUsername: String,
    val receiverUsername: String,
    val invalidTime: Int,
    val totalFee: Int,
    val amount: Double,
    val paySubtype: String,
    val transferAttach: String,
    val rawXml: String
) {
    val pending: Boolean
        get() = paySubtype.isBlank() || paySubtype in PENDING_PAY_SUBTYPES
}

private val PENDING_PAY_SUBTYPES = setOf("1", "7", "21", "27")

object TransferMessageParser {
    fun isLikelyTransferText(content: String?): Boolean = parse(content, null) != null

    fun parse(content: String?, fallbackPayer: String?): TransferMessageInfo? {
        val xml = extractXml(content)
        if (xml.isBlank() || !looksLikeTransfer(xml)) return null

        val transactionId = tag(xml, "transcationid")
            .ifBlank { tag(xml, "transactionid") }
            .ifBlank { tag(xml, "transaction_id") }
        val transId = tag(xml, "transferid")
            .ifBlank { tag(xml, "transfer_id") }
            .ifBlank { tag(xml, "trans_id") }
        if (transactionId.isBlank() || transId.isBlank()) return null
        val payer = tag(xml, "payer_username")
            .ifBlank { tag(xml, "payerusername") }
            .ifBlank { tag(xml, "fromusername") }
            .ifBlank { fallbackPayer.orEmpty() }
        val receiver = tag(xml, "receiver_username")
            .ifBlank { tag(xml, "receiverusername") }
            .ifBlank { tag(xml, "tousername") }
        val invalidTime = tag(xml, "invalidtime").toIntOrNull() ?: 0
        val fen = tag(xml, "total_fee").toIntOrNull() ?: tag(xml, "feederval").toIntOrNull()
            ?: parseAmountInFen(tag(xml, "feedesc"))
        val paySubtype = tag(xml, "paysubtype")
        return TransferMessageInfo(
            transactionId = transactionId,
            transId = transId,
            payerUsername = payer,
            receiverUsername = receiver,
            invalidTime = invalidTime,
            totalFee = fen,
            amount = fen / 100.0,
            paySubtype = paySubtype,
            transferAttach = tag(xml, "transfer_attach").ifBlank { tag(xml, "transferattach") },
            rawXml = xml
        )
    }

    fun containsKeywords(text: String, keywords: String): Boolean {
        if (text.isBlank() || keywords.isBlank()) return false
        return keywords.split("|", ",", "，")
            .map { it.trim() }
            .any { it.isNotEmpty() && text.contains(it, ignoreCase = true) }
    }

    private fun extractXml(content: String?): String {
        if (content.isNullOrBlank()) return ""
        val index = content.indexOf(":\n")
        return if (index > 0 && content.indexOf('<') > index) {
            content.substring(index + 2)
        } else {
            content
        }
    }

    private fun looksLikeTransfer(xml: String): Boolean {
        if (!xml.contains("<wcpayinfo")) return false
        val type = tag(xml, "type")
        return type.isEmpty() || type == "2000" || type == "2011"
    }

    private fun tag(xml: String, tag: String): String = XmlValueReader.getAppMsgValue(xml, tag)

    private fun parseAmountInFen(description: String): Int {
        val amount = description.replace(Regex("[^0-9.]"), "").toBigDecimalOrNull() ?: return 0
        return runCatching { amount.movePointRight(2).intValueExact() }.getOrDefault(0)
    }
}
