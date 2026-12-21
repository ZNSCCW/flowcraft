package com.flowcraft.engine.expression;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves {@code {{path.to.value}}} placeholders recursively across Strings, Maps, and Lists.
 */
@Component
public class TemplateResolver {

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_\\.\\[\\]-]+)\\s*}}");
    private static final Pattern EXACT_PLACEHOLDER = Pattern.compile("^\\{\\{\\s*([a-zA-Z0-9_\\.\\[\\]-]+)\\s*}}$");
    private static final Pattern INDEX_SEGMENT = Pattern.compile("^([a-zA-Z0-9_-]+)\\[(\\d+)]$");

    /**
     * Recursively resolves placeholders inside a node configuration map without mutating the original map.
     */
    public Map<String, Object> resolveMap(Map<String, Object> source, Map<String, Object> context) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> resolved = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            resolved.put(entry.getKey(), resolveValue(entry.getValue(), context));
        }
        return resolved;
    }

    @SuppressWarnings("unchecked")
    public Object resolveValue(Object raw, Map<String, Object> context) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof String str) {
            return resolveString(str, context);
        }
        if (raw instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), resolveValue(entry.getValue(), context));
            }
            return out;
        }
        if (raw instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(resolveValue(item, context));
            }
            return out;
        }
        return raw;
    }

    /**
     * Resolves a string template. If the entire string is a single placeholder (e.g. {@code "{{http_1.body.count}}"}),
     * the original typed object is returned instead of converting to a String.
     */
    public Object resolveString(String template, Map<String, Object> context) {
        if (template == null || !template.contains("{{")) {
            return template;
        }
        Matcher exact = EXACT_PLACEHOLDER.matcher(template.trim());
        if (exact.matches()) {
            return extractPath(exact.group(1), context);
        }

        Matcher matcher = PLACEHOLDER_PATTERN.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            Object val = extractPath(matcher.group(1), context);
            String replacement = (val == null) ? "" : String.valueOf(val);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    public String resolveToString(String template, Map<String, Object> context) {
        Object val = resolveString(template, context);
        return val == null ? "" : String.valueOf(val);
    }

    /**
     * Navigates dot and array-index paths (e.g. {@code http_1.body.items[0].title}) safely.
     */
    public Object extractPath(String path, Map<String, Object> context) {
        if (path == null || path.isBlank() || context == null) {
            return null;
        }
        String[] segments = path.split("\\.");
        Object current = context;
        for (String segment : segments) {
            if (current == null) {
                return null;
            }
            Matcher indexed = INDEX_SEGMENT.matcher(segment);
            if (indexed.matches()) {
                String key = indexed.group(1);
                int idx;
                try {
                    idx = Integer.parseInt(indexed.group(2));
                } catch (NumberFormatException ignored) {
                    return null;
                }
                current = readProperty(current, key);
                current = readIndex(current, idx);
            } else {
                current = readProperty(current, segment);
            }
        }
        return current;
    }

    private Object readProperty(Object target, String key) {
        if (target instanceof Map<?, ?> map) {
            return map.get(key);
        }
        if (target instanceof List<?> list) {
            try {
                int idx = Integer.parseInt(key);
                return readIndex(list, idx);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private Object readIndex(Object target, int idx) {
        if (target instanceof List<?> list && idx >= 0 && idx < list.size()) {
            return list.get(idx);
        }
        return null;
    }
}
