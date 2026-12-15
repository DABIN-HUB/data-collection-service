package com.wangbin.collector.core.config.persistence;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;

import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 可移植模板格式。只允许无身份的建模字段；连接、主题、站号、云映射由每个实例重新输入。 */
public record ProjectTemplate(int format, Kind kind, String name, String model, List<Profile> profiles) {
    /** 当前格式版本，区别于每个模板的发布版本。 */
    public static final int FORMAT = 1;
    /** 单个项目模板的设备上限。 */
    public static final int MAX_PROFILES = 100;
    /** 单次模板提取及下发的点位总数上限。 */
    public static final int MAX_POINTS = 5000;
    /** 便携文档的字符上限，不接收任意整库备份。 */
    private static final int MAX_DOCUMENT = 2_000_000;
    /** 模板仅允许简单数字寄存器地址；路径、主题和复杂映射必须在实例内设置。 */
    private static final Pattern NUMERIC = Pattern.compile("[0-9]{1,10}");
    /** 禁止将生成的设备、点位身份或掩码作为普通文案带出。 */
    private static final Pattern IDENTITY = Pattern.compile("(?i)[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}");
    /** 导入和库存回读共享严格解析，禁止隐式转型、重复键或悄悄丢弃额外字段。 */
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS, DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .disable(com.fasterxml.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS).build();

    public enum Kind { DEVICE, POINTS, PROJECT }

    /** 项目内仅携带可读相对路径，不恢复分组主键或绑定原设备。 */
    public record Profile(List<String> path, String protocol, long interval, List<ProjectCatalog.Field> points) {
        public Profile {
            require(path != null && path.size() <= 4 && path.stream().allMatch(s -> label(s, 80)));
            require(protocol != null && protocol.matches("[A-Za-z0-9_.-]{1,64}"));
            require(interval >= 100 && interval <= Integer.MAX_VALUE);
            require(points != null && !points.isEmpty() && points.size() <= MAX_POINTS);
            var codes = new HashSet<String>();
            for (ProjectCatalog.Field p : points) {
                require(p != null && label(p.pointCode(), 96) && codes.add(p.pointCode()) && label(p.pointName(), 128));
                require(p.address() != null && (p.address().isEmpty() || NUMERIC.matcher(p.address()).matches()));
                require(label(p.dataType(), 48) && (p.unit() == null || p.unit().isEmpty() || label(p.unit(), 32)));
                require((p.scalingFactor() == null || Double.isFinite(p.scalingFactor()))
                        && (p.offset() == null || Double.isFinite(p.offset())));
            }
            path = List.copyOf(path);
            points = List.copyOf(points);
        }
    }

    public ProjectTemplate {
        require(format == FORMAT && kind != null && label(name, 80) && label(model, 80));
        require(profiles != null && !profiles.isEmpty() && profiles.size() <= MAX_PROFILES);
        require(kind == Kind.PROJECT || profiles.size() == 1);
        int count = 0;
        for (Profile profile : profiles) {
            require(profile != null && (kind == Kind.PROJECT) == !profile.path().isEmpty());
            count += profile.points().size();
            require(count <= MAX_POINTS);
        }
        profiles = List.copyOf(profiles);
    }

    public static ProjectTemplate parse(String text) {
        require(text != null && text.length() <= MAX_DOCUMENT);
        try {
            ProjectTemplate value = JSON.readValue(text, ProjectTemplate.class);
            require(value != null);
            return value;
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("模板格式不兼容：仅支持格式 1、白名单字段及完整点表");
        }
    }

    public String serialize() {
        try {
            String text = JSON.writeValueAsString(this);
            require(text.length() <= MAX_DOCUMENT);
            return text;
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("模板无法序列化");
        }
    }

    public String protocolSummary() {
        return profiles.stream().map(Profile::protocol).distinct().sorted().collect(Collectors.joining(","));
    }

    public static String address(String candidate) {
        return candidate != null && NUMERIC.matcher(candidate).matches() ? candidate : "";
    }

    private static boolean label(String s, int max) {
        return s != null && !s.isBlank() && s.equals(s.strip()) && s.length() <= max
                && s.chars().noneMatch(Character::isISOControl) && !s.contains("://") && !s.contains("=")
                && !s.contains("{") && !s.contains("}") && !s.contains("******") && !IDENTITY.matcher(s).find();
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("模板格式、字段、点位数量或版本不兼容");
    }
}
