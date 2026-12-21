package com.flowcraft.common;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Recursively masks sensitive credentials/headers before persisting node input snapshots to MySQL.
 */
public final class SensitiveDataMasker {

    private static final String MASK = "***";

    private SensitiveDataMasker() {
    }

    public static Map<String, Object> maskNodeInput(Map<String, Object> input) {
        if (input == null || input.isEmpty()) {
            return Map.of();
        }
        return maskMap(input, false);
    }

    private static Map<String, Object> maskMap(Map<?, ?> source, boolean insideHeaders) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object val = entry.getValue();
            boolean isHeadersBlock = insideHeaders || "headers".equalsIgnoreCase(key);

            if (isSensitiveKey(key, insideHeaders)) {
                copy.put(key, maskValue(val));
            } else if (val instanceof Map<?, ?> nestedMap) {
                copy.put(key, maskMap(nestedMap, isHeadersBlock));
            } else if (val instanceof List<?> nestedList) {
                copy.put(key, maskList(nestedList, isHeadersBlock));
            } else {
                copy.put(key, val);
            }
        }
        return copy;
    }

    private static List<Object> maskList(List<?> source, boolean insideHeaders) {
        List<Object> copy = new ArrayList<>(source.size());
        for (Object item : source) {
            if (item instanceof Map<?, ?> nestedMap) {
                copy.add(maskMap(nestedMap, insideHeaders));
            } else if (item instanceof List<?> nestedList) {
                copy.add(maskList(nestedList, insideHeaders));
            } else {
                copy.add(item);
            }
        }
        return copy;
    }

    private static boolean isSensitiveKey(String key, boolean insideHeaders) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        if (insideHeaders && ("authorization".equals(lower)
                || "cookie".equals(lower)
                || "set-cookie".equals(lower)
                || "proxy-authorization".equals(lower))) {
            return true;
        }
        return lower.contains("apikey")
                || lower.contains("api-key")
                || lower.contains("api_key")
                || lower.contains("secret")
                || lower.contains("password")
                || lower.contains("passwd")
                || lower.contains("access-token")
                || lower.contains("auth-token")
                || lower.equals("authorization")
                || lower.equals("token");
    }

    private static Object maskValue(Object val) {
        if (val == null) {
            return null;
        }
        String str = String.valueOf(val);
        if (str.length() <= 6) {
            return MASK;
        }
        return str.substring(0, 3) + MASK + str.substring(str.length() - 2);
    }
}
