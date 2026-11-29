package com.zdan.paimengaicodemother.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.jsoup.parser.Parser;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/** 屏蔽模型生成内容中的私有图片地址和 COS 授权参数。 */
public final class SensitiveImageReferences {
    private static final String REDACTED = "[私有图片地址已隐藏]";
    private static final Pattern PRIVATE_REFERENCE = Pattern.compile(
            "/(?:api/)?app/chat/images/[^/\\s]+/content\\b|(?:^|/)chat-attachments/"
                    + "|\\bq-(?:sign-algorithm|ak|sign-time|key-time|header-list|url-param-list|signature)\\s*=",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ESCAPE = Pattern.compile(
            "\\\\(?:u\\{([0-9a-f]{1,6})}|u([0-9a-f]{4})|x([0-9a-f]{2})|([0-9a-f]{1,6})[ \\t\\r\\n\\f]?|(/)|\\r?\\n)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TOKEN = Pattern.compile("[^\\s<>\\\"'`(){}\\[\\]]+");
    private static final Pattern PERCENT_RUN = Pattern.compile("(?:%[0-9a-fA-F]{2})+");
    private final String privateHost;

    public SensitiveImageReferences(String privateBucket) {
        privateHost = privateBucket == null || privateBucket.isBlank()
                ? null : privateBucket.strip().toLowerCase(Locale.ROOT) + ".cos.";
    }

    public boolean contains(String value) {
        for (int depth = 0; depth < 8; depth++) {
            if (PRIVATE_REFERENCE.matcher(value).find()
                    || privateHost != null && value.toLowerCase(Locale.ROOT).contains(privateHost)) {
                return true;
            }
            String decoded = decode(Parser.unescapeEntities(value, false));
            if (decoded.equals(value)) {
                return false;
            }
            value = decoded;
        }
        return true;
    }

    private static String decode(String value) {
        String urlDecoded = PERCENT_RUN.matcher(value).replaceAll(match -> java.util.regex.Matcher.quoteReplacement(
                URLDecoder.decode(match.group(), StandardCharsets.UTF_8)));
        return ESCAPE.matcher(urlDecoded).replaceAll(match -> {
            if (match.group(5) != null) {
                return "/";
            }
            for (int group = 1; group <= 4; group++) {
                String digits = match.group(group);
                if (digits != null) {
                    int codePoint = Integer.parseInt(digits, 16);
                    return codePoint > 0 && Character.isValidCodePoint(codePoint)
                            ? java.util.regex.Matcher.quoteReplacement(Character.toString(codePoint)) : "\uFFFD";
                }
            }
            return "";
        });
    }

    public String redact(String value) {
        if (!contains(value)) {
            return value;
        }
        String filtered = TOKEN.matcher(value)
                .replaceAll(match -> contains(match.group()) ? REDACTED : java.util.regex.Matcher.quoteReplacement(match.group()));
        return contains(filtered) ? REDACTED : filtered;
    }

    public JsonNode redact(JsonNode value) {
        if (value.isObject()) {
            var result = JsonNodeFactory.instance.objectNode();
            value.fields().forEachRemaining(field -> {
                if (!contains(field.getKey())) {
                    result.set(field.getKey(), redact(field.getValue()));
                }
            });
            return result;
        }
        if (value.isArray()) {
            var result = JsonNodeFactory.instance.arrayNode();
            value.forEach(item -> result.add(redact(item)));
            return result;
        }
        return value.isTextual() ? JsonNodeFactory.instance.textNode(redact(value.textValue())) : value;
    }
}
