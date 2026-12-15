package com.wangbin.collector.core.alarm;

import com.wangbin.collector.common.domain.entity.AlarmRule;

import java.util.Map;
import java.util.Set;

/** 点位规则的数值边界。无效条件不能被当作恢复证据。 */
public record AlarmRulePolicy(String operator, double threshold, double hysteresis,
                              long triggerMillis, long recoveryMillis, long maxGapMillis,
                              int triggerCount, int recoveryCount) {
    /** 没有显式配置时，超过一分钟的间断不能累计为连续证据。 */
    public static final int DEFAULT_GAP_SECONDS = 60;
    /** 仅允许点位规则实体支持的运算符。 */
    private static final Set<String> OPERATORS = Set.of(">", ">=", "<", "<=", "==", "!=");

    public static AlarmRulePolicy resolve(AlarmRule rule) {
        Map<String, Object> config = rule.getAdditionalConfig() == null ? Map.of() : rule.getAdditionalConfig();
        String operator = rule.getOperator();
        Double threshold = rule.getThreshold();
        int duration = rule.getDuration() == null ? 0 : rule.getDuration();
        double band = number(config, AlarmConfigKeys.HYSTERESIS, 0);
        int recovery = integer(config, AlarmConfigKeys.RECOVERY_DURATION, 0, 0, Integer.MAX_VALUE);
        int gap = integer(config, AlarmConfigKeys.MAX_GAP_SECONDS, DEFAULT_GAP_SECONDS, 1, 86400);
        int triggers = integer(config, AlarmConfigKeys.TRIGGER_COUNT, 1, 1, 10000);
        int recoveries = integer(config, AlarmConfigKeys.RECOVERY_COUNT, 1, 1, 10000);
        if (operator == null || !OPERATORS.contains(operator) || threshold == null || !Double.isFinite(threshold)
                || !Double.isFinite(band) || band < 0 || duration < 0 || recovery < 0 || gap < 1
                || triggers < 1 || recoveries < 1 || (band > 0 && (operator.equals("==") || operator.equals("!=")))
                || !Double.isFinite(operator.startsWith(">") ? threshold - band : threshold + band)) {
            return null;
        }
        return new AlarmRulePolicy(operator, threshold, band, duration * 1000L, recovery * 1000L,
                gap * 1000L, triggers, recoveries);
    }

    /** 先排除仍命中的值，避免 >= 和 <= 在零回差边界反复恢复。 */
    boolean recovered(double value, boolean matched) {
        if (matched) return false;
        return switch (operator) {
            case ">", ">=" -> value <= threshold - hysteresis;
            case "<", "<=" -> value >= threshold + hysteresis;
            default -> true;
        };
    }

    private static int integer(Map<String, Object> config, String key, int fallback, int min, int max) {
        double value = number(config, key, fallback);
        return value >= min && value <= max && value == Math.rint(value) ? (int) value : -1;
    }

    private static double number(Map<String, Object> config, String key, int fallback) {
        if (!config.containsKey(key)) return fallback;
        Object value = config.get(key);
        if (value instanceof Number number) return number.doubleValue();
        if (value instanceof String text && !text.isBlank() && text.length() <= 64) {
            try {
                return new java.math.BigDecimal(text.trim()).doubleValue();
            } catch (NumberFormatException invalid) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }
}
