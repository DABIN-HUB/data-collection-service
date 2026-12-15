package com.wangbin.collector.core.config.protocol;

import com.wangbin.collector.common.domain.entity.DataPoint;
import com.wangbin.collector.core.collector.protocol.mqtt.MqttPointOptions;
import com.wangbin.collector.core.connection.adapter.HttpUrlResolver;

import java.util.Map;
import java.util.regex.Pattern;

/** 只展开显式序号，不解析设备、凭据或连接上下文，不向目标发起请求。 */
enum PathPointAddressPlanner implements PointAddressPlanner {
    MQTT {
        @Override
        public String description() {
            return "主题模板只允许一个 {index}，从 1 起。先展开设备变量，不生成通配主题；同主题不同显式 JSON 路径可复用";
        }

        @Override
        public Span locate(Point point) {
            String topic = point.dimensions() == null ? null : point.dimensions().topic();
            if (topic == null || topic.isBlank()) topic = point.address();
            if (topic.length() > 512 || topic.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("MQTT 主题过长或含控制字符");
            }
            if (topic.contains("+") || topic.contains("#") || topic.contains("{") || topic.contains("}")) {
                throw new IllegalArgumentException("需要具体 MQTT 主题");
            }
            DataPoint source = new DataPoint();
            source.setAddress(topic);
            if (point.selector() != null) {
                if (!JSON_PATH.matcher(point.selector()).matches()) {
                    throw new IllegalArgumentException("需要明确的 MQTT JSON 字段路径");
                }
                source.setAdditionalConfig(Map.of(JSON_PATH_FIELD, point.selector()));
            }
            MqttPointOptions options = MqttPointOptions.from(source, 0);
            return new Span(options.getTopic(), 0, 1, options.getJsonPath());
        }
    },
    HTTP {
        @Override
        public String description() {
            return "相对路径示例 /data/{index}，序号从 1 起；点位地址是请求或响应映射键，不替换连接端点";
        }

        @Override
        public Span locate(Point point) {
            String path = point.address();
            if (!PATH.matcher(path).matches() || path.contains("//") || path.contains("/../")
                    || path.contains("/./") || path.endsWith("/..") || path.endsWith("/.")) {
                throw new IllegalArgumentException("HTTP 仅接受不含查询、片段、转义和跳转的相对路径");
            }
            String normalized = HttpUrlResolver.resolve(VALIDATION_BASE, path, Map.of()).getRawPath();
            return new Span(normalized, 0, 1);
        }
    };

    /** 唯一的离线序号占位符，不与运行时的设备模板混用。 */
    private static final String INDEX = "{index}";
    /** 仅用于现有 URI 拼接逻辑的语法检查，不解析域名或访问网络。 */
    private static final String VALIDATION_BASE = "https://example.invalid";
    /** 限定为简单路径段，不支持主机、查询、片段或编码分隔符。 */
    private static final Pattern PATH = Pattern.compile("/[a-zA-Z0-9_./~-]+");
    /** 沿用 MQTT 点位的解析路径字段。 */
    private static final String JSON_PATH_FIELD = "jsonPath";
    /** 仅允许无通配的单值字段选择，避免把表达式差异当作不同字段。 */
    private static final Pattern JSON_PATH = Pattern.compile("\\$(?:\\.[a-zA-Z_][a-zA-Z0-9_]*)+");

    @Override
    public Sequence sequence(Point point) {
        String template = point.address();
        int index = template.indexOf(INDEX);
        if (index < 0 || index != template.lastIndexOf(INDEX) || template.contains("${")) {
            throw new IllegalArgumentException("路径须包含且仅包含一个 {index} 序号");
        }
        return new Sequence(1, delta -> template.replace(INDEX, Long.toString(delta + 1)));
    }
}
