package h.Hchat.utils;

import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class XmlValueReader {
    private static final Pattern TAG = Pattern.compile(
            "<!\\[CDATA\\[.*?\\]\\]>|<!--.*?-->|<\\?.*?\\?>|<(/?)([\\w.:-]+)(?:\\s[^<>]*?)?(/?)>", Pattern.DOTALL);
    private static final Pattern PARTS = Pattern.compile("<!\\[CDATA\\[(.*?)\\]\\]>|([^<]+)", Pattern.DOTALL);
    private static final Pattern ENTITIES = Pattern.compile("&(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);");

    private XmlValueReader() {}

    public static String getTagValue(String xml, String tag) {
        if (xml == null || xml.isEmpty() || tag == null || tag.isEmpty()) return "";
        if (xml.indexOf('<') < 0 || !xml.contains("<" + tag + ">")) return "";
        String name = Pattern.quote(tag);
        // 闭合标签以 < 为边界，占有量词避免长文本及多片段的逐字符递归回溯。
        Matcher element = Pattern.compile("<!\\[CDATA\\[.*?\\]\\]>|<!--.*?-->|<" + name
                + ">((?:<!\\[CDATA\\[.*?\\]\\]>|[^<])*+)</" + name + ">", Pattern.DOTALL).matcher(xml);
        while (element.find()) {
            if (element.group(1) == null) continue;
            return decodeText(element.group(1));
        }
        return "";
    }

    // 只沿当前 msg/appmsg/wcpayinfo 路径读取，引用或合并记录中的同名字段属于原消息。
    public static String getAppMsgValue(String xml, String tag) {
        return readAppMsgField(xml, tag, false);
    }

    // 引用回复只读取本条消息的来源，跳过 refermsg、正文 CDATA 和合并记录。
    public static String getAppMsgSource(String xml) {
        return readAppMsgField(xml, "msgsource", true);
    }

    private static String readAppMsgField(String xml, String tag, boolean keepXml) {
        if (xml == null || !xml.contains("<" + tag)) return "";
        Matcher token = TAG.matcher(xml);
        ArrayList<String> parents = new ArrayList<>(4);
        int valueStart = -1;
        int valueDepth = -1;
        for (int pos = xml.indexOf('<'); pos >= 0; pos = xml.indexOf('<', token.end())) {
            if (!token.region(pos, xml.length()).lookingAt()) return "";
            String name = token.group(2);
            if (name == null) continue;
            boolean closing = !token.group(1).isEmpty();
            if (valueStart >= 0 && closing && parents.size() == valueDepth && tag.equals(name)) {
                if (keepXml) return xml.substring(valueStart, pos);
                return decodeText(xml.substring(valueStart, pos)).trim();
            }
            if (valueStart >= 0 && !keepXml) return "";
            if (closing) {
                if (parents.isEmpty() || !name.equals(parents.remove(parents.size() - 1))) return "";
                // 旧红包内容也可能是多个并列字段。完整消息结束后则忽略尾随的其他消息。
                if (parents.isEmpty() && ("msg".equals(name) || "appmsg".equals(name)
                        || "wcpayinfo".equals(name))) break;
            } else if (token.group(3).isEmpty()) {
                if (tag.equals(name) && isMessagePath(parents, tag)) {
                    valueStart = token.end();
                    valueDepth = parents.size() + 1;
                }
                parents.add(name);
            }
        }
        return "";
    }

    private static boolean isMessagePath(ArrayList<String> parents, String tag) {
        int depth = 0;
        if (!parents.isEmpty() && "msg".equals(parents.get(0))) depth++;
        boolean app = depth < parents.size() && "appmsg".equals(parents.get(depth));
        if (app) depth++;
        if ("type".equals(tag)) return app && depth == parents.size();
        if ("msgsource".equals(tag)) return depth > 0 && depth == parents.size();
        // 兼容只带 wcpayinfo 或 nativeurl 的精简消息。
        if (depth < parents.size() && "wcpayinfo".equals(parents.get(depth))) depth++;
        return depth == parents.size();
    }

    private static String decodeText(String text) {
        Matcher parts = PARTS.matcher(text);
        StringBuilder value = new StringBuilder();
        while (parts.find()) value.append(parts.group(1) != null
                ? parts.group(1) : decodeEntities(parts.group(2)));
        return value.toString();
    }

    private static String decodeEntities(String text) {
        Matcher entity = ENTITIES.matcher(text);
        StringBuffer result = new StringBuffer();
        while (entity.find()) {
            String token = entity.group();
            String value = token;
            switch (token) {
                case "&amp;": value = "&"; break;
                case "&lt;": value = "<"; break;
                case "&gt;": value = ">"; break;
                case "&quot;": value = "\""; break;
                case "&apos;": value = "'"; break;
                default:
                    try {
                        boolean hex = token.startsWith("&#x");
                        int code = Integer.parseInt(token.substring(hex ? 3 : 2, token.length() - 1), hex ? 16 : 10);
                        if (code == 9 || code == 10 || code == 13
                                || code >= 0x20 && code <= 0xD7FF
                                || code >= 0xE000 && code <= 0xFFFD
                                || code >= 0x10000 && code <= 0x10FFFF) {
                            value = new String(Character.toChars(code));
                        }
                    } catch (IllegalArgumentException ignored) {}
            }
            entity.appendReplacement(result, Matcher.quoteReplacement(value));
        }
        entity.appendTail(result);
        return result.toString();
    }
}
