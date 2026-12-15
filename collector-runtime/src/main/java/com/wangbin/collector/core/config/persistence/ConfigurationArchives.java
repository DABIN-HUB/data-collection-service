package com.wangbin.collector.core.config.persistence;

import java.util.List;

/** 物理备份仅在安装专属目录内操作。所有编号均由服务生成，不接受主机路径。 */
public interface ConfigurationArchives {
    record Entry(String id, String createdAt, int schema, String revision, long bytes, String sha256) { }
    record Overview(int schema, String revision, long requiredBytes, long freeBytes, int availableSlots,
                    List<Entry> backups, int incomplete) { }
    record Inspection(Entry backup, String currentRevision, boolean sameRevision, boolean sufficientSpace,
                      boolean compatible, String isolatedCopy) { }

    Overview archiveOverview();
    Entry createArchive(String expectedRevision);
    Inspection inspectArchive(String id);
    Inspection rehearseArchive(String id, String expectedHash, String expectedRevision);
}
