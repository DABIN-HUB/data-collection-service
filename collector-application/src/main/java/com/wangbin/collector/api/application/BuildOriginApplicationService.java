package com.wangbin.collector.api.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Properties;

/** 仅读取当前服务端随包携带的控制台构建记录，不探查主机工作区、环境变量或凭据。 */
@Service
@RequiredArgsConstructor
public class BuildOriginApplicationService {
    private static final String BASE = "static/desktop/";
    private static final int MAX_METADATA_BYTES = 8192;
    private static final int MAX_ENTRY_BYTES = 2 * 1024 * 1024;
    private final ObjectMapper mapper;

    /** 构建时的源码指纹不涵盖受保护配置，也不等价于 JAR 文件的校验值。 */
    public record Origin(int format, String revision, Boolean modified, String sourceSha256, String desktopVersion,
                         String node, String generatedAt, String lockSha256, String entrySha256, String webSha256,
                         int webCount) { }

    /** 状态仅说明随包入口的核对结果，整包须对照外部交付清单。 */
    public record Summary(String status, Origin origin) { }

    /** 只认启动模块随包生成的内部构建版本，不从依赖清单、环境或发行标签推断。 */
    public Optional<String> backendVersion() {
        var resource = new ClassPathResource("META-INF/collector-boot-build.properties");
        try (InputStream stream = resource.getInputStream()) {
            byte[] bytes = stream.readNBytes(MAX_METADATA_BYTES + 1);
            if (bytes.length > MAX_METADATA_BYTES) return Optional.empty();
            Properties build = new Properties();
            build.load(new ByteArrayInputStream(bytes));
            if (!"com.wangbin".equals(build.getProperty("build.group"))
                    || !"collector-boot".equals(build.getProperty("build.artifact"))) return Optional.empty();
            return Optional.ofNullable(build.getProperty("build.version"))
                    .filter(v -> v.matches("[0-9]{1,8}(?:\\.[0-9]{1,8}){1,3}(?:-SNAPSHOT)?"));
        } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
            return Optional.empty();
        }
    }

    public Summary read() {
        ClassPathResource manifest = new ClassPathResource(BASE + "build-origin.json");
        if (!manifest.exists()) return new Summary("ABSENT", null);
        try (InputStream stream = manifest.getInputStream();
             InputStream entry = new ClassPathResource(BASE + "index.html").getInputStream()) {
            byte[] data = stream.readNBytes(MAX_METADATA_BYTES + 1);
            if (data.length > MAX_METADATA_BYTES) return new Summary("INVALID", null);
            Origin origin = mapper.readerFor(Origin.class).with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(data);
            if (!valid(origin)) return new Summary("INVALID", null);
            byte[] index = entry.readNBytes(MAX_ENTRY_BYTES + 1);
            if (index.length > MAX_ENTRY_BYTES || !origin.entrySha256().equals(
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(index)))) {
                return new Summary("MISMATCH", null);
            }
            return new Summary("ENTRY_MATCHED", origin);
        } catch (IOException | NoSuchAlgorithmException | IllegalArgumentException ex) {
            return new Summary("UNAVAILABLE", null);
        }
    }

    private static boolean valid(Origin o) {
        if (o == null || o.format() != 1 || o.webCount() < 1 || !hash(o.entrySha256()) || !hash(o.webSha256())
                || !hash(o.lockSha256()) || !version(o.node()) || !version(o.desktopVersion())
                || o.generatedAt() == null || !o.generatedAt().matches("[0-9TZ:.\\-]{20,30}")) return false;
        if (o.revision() == null) return o.modified() == null && o.sourceSha256() == null;
        return o.revision().matches("(?:[a-f0-9]{40}|[a-f0-9]{64})") && o.modified() != null && hash(o.sourceSha256());
    }

    private static boolean hash(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }

    private static boolean version(String value) {
        return value != null && value.matches("[0-9][0-9a-zA-Z.+-]{0,63}");
    }
}
