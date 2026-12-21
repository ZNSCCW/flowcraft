package com.flowcraft.module.execution;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.flowcraft.module.execution.entity.WfExecution;
import com.flowcraft.module.execution.entity.WfNodeExecution;
import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Applies MyBatis-Plus {@link LambdaUpdateWrapper} assignments (including explicit nulls)
 * onto in-memory test entities so unit tests verify real wrapper column/value semantics.
 */
final class InMemoryWrapperUpdater {

    private static final Pattern ASSIGN_PATTERN =
            Pattern.compile("([a-zA-Z0-9_]+)\\s*=\\s*#\\{ew\\.paramNameValuePairs\\.([^}]+)}");

    static {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, WfExecution.class);
        TableInfoHelper.initTableInfo(assistant, WfNodeExecution.class);
    }

    private InMemoryWrapperUpdater() {
    }

    static void ensureInitialized() {
        // triggers static initializer for MyBatis-Plus lambda cache in Mockito tests
    }

    static void applyToExecution(Map<Long, WfExecution> store, LambdaUpdateWrapper<WfExecution> wrapper) {
        Long id = extractTargetId(wrapper, store);
        WfExecution row = store.get(id);
        if (row == null) {
            return;
        }
        Map<String, Object> sets = extractSetColumns(wrapper);
        if (sets.containsKey("status")) row.setStatus((String) sets.get("status"));
        if (sets.containsKey("error_message")) row.setErrorMessage((String) sets.get("error_message"));
        if (sets.containsKey("started_at")) row.setStartedAt((LocalDateTime) sets.get("started_at"));
        if (sets.containsKey("finished_at")) row.setFinishedAt((LocalDateTime) sets.get("finished_at"));
        if (sets.containsKey("duration_ms")) row.setDurationMs((Long) sets.get("duration_ms"));
    }

    static void applyToNodeExecution(Map<Long, WfNodeExecution> store, LambdaUpdateWrapper<WfNodeExecution> wrapper) {
        Long id = extractTargetId(wrapper, store);
        WfNodeExecution row = store.get(id);
        if (row == null) {
            return;
        }
        Map<String, Object> sets = extractSetColumns(wrapper);
        if (sets.containsKey("status")) row.setStatus((String) sets.get("status"));
        if (sets.containsKey("attempt_count")) row.setAttemptCount((Integer) sets.get("attempt_count"));
        if (sets.containsKey("reused")) row.setReused((Integer) sets.get("reused"));
        if (sets.containsKey("selected_handle")) row.setSelectedHandle((String) sets.get("selected_handle"));
        if (sets.containsKey("input_json")) row.setInputJson((String) sets.get("input_json"));
        if (sets.containsKey("output_json")) row.setOutputJson((String) sets.get("output_json"));
        if (sets.containsKey("error_message")) row.setErrorMessage((String) sets.get("error_message"));
        if (sets.containsKey("started_at")) row.setStartedAt((LocalDateTime) sets.get("started_at"));
        if (sets.containsKey("finished_at")) row.setFinishedAt((LocalDateTime) sets.get("finished_at"));
        if (sets.containsKey("duration_ms")) row.setDurationMs((Long) sets.get("duration_ms"));
    }

    private static Map<String, Object> extractSetColumns(LambdaUpdateWrapper<?> wrapper) {
        Map<String, Object> result = new LinkedHashMap<>();
        String sqlSet = wrapper.getSqlSet();
        if (sqlSet == null) {
            return result;
        }
        Map<String, Object> params = wrapper.getParamNameValuePairs();
        Matcher matcher = ASSIGN_PATTERN.matcher(sqlSet);
        while (matcher.find()) {
            String col = matcher.group(1);
            String paramKey = matcher.group(2);
            result.put(col, params.get(paramKey));
        }
        return result;
    }

    private static Long extractTargetId(LambdaUpdateWrapper<?> wrapper, Map<Long, ?> store) {
        String where = wrapper.getSqlSegment();
        Map<String, Object> params = wrapper.getParamNameValuePairs();
        if (where != null) {
            Matcher matcher = ASSIGN_PATTERN.matcher(where);
            while (matcher.find()) {
                if ("id".equalsIgnoreCase(matcher.group(1))) {
                    Object val = params.get(matcher.group(2));
                    if (val instanceof Long id) {
                        return id;
                    }
                }
            }
        }
        for (Object val : params.values()) {
            if (val instanceof Long id && store.containsKey(id)) {
                return id;
            }
        }
        return null;
    }
}
