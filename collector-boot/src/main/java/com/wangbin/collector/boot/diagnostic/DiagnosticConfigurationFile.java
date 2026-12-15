package com.wangbin.collector.boot.diagnostic;

import com.wangbin.collector.api.application.diagnostic.DiagnosticCapacity;
import com.wangbin.collector.config.sqlite.database.SqliteDatabase;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/** 只定位当前安装已打开的主库，供诊断读取文件属性；不猜测默认目录、不创建或打开数据库。 */
@Component
@RequiredArgsConstructor
public final class DiagnosticConfigurationFile implements DiagnosticCapacity.ConfigurationFile {
    private final ObjectProvider<SqliteDatabase> database;

    @Override
    public Path current() {
        var active = database.getIfAvailable();
        return active == null ? null : active.path();
    }
}
