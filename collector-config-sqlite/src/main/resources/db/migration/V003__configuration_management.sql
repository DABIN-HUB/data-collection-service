CREATE TABLE dc_installation (
    singleton INTEGER PRIMARY KEY CHECK(singleton=1),
    installation_id TEXT NOT NULL UNIQUE CHECK(length(installation_id)=32)
);
CREATE TABLE dc_operation_audit (
    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
    request_id TEXT NOT NULL CHECK(length(request_id) BETWEEN 1 AND 64),
    actor TEXT NOT NULL CHECK(length(actor) BETWEEN 1 AND 160),
    source TEXT NOT NULL CHECK(length(source) BETWEEN 1 AND 32),
    device_id TEXT,
    action TEXT NOT NULL CHECK(length(action) BETWEEN 1 AND 128),
    result TEXT NOT NULL CHECK(result IN ('ATTEMPT','REJECTED','FAILED','UNKNOWN','ACCEPTED','COMPLETED','COMMITTED')),
    occurred_ms INTEGER NOT NULL,
    revision INTEGER UNIQUE REFERENCES dc_config_revision(revision)
);
CREATE INDEX idx_dc_audit_device ON dc_operation_audit(device_id,sequence);
CREATE INDEX idx_dc_audit_time ON dc_operation_audit(occurred_ms,sequence);
CREATE INDEX idx_dc_audit_request ON dc_operation_audit(request_id,sequence);
CREATE TABLE dc_device_version (
    revision INTEGER PRIMARY KEY REFERENCES dc_config_revision(revision),
    device_id TEXT NOT NULL,
    incarnation TEXT NOT NULL,
    actor TEXT NOT NULL,
    source TEXT NOT NULL,
    operation TEXT NOT NULL CHECK(operation IN ('CREATE','UPDATE','DELETE')),
    snapshot_json TEXT NOT NULL CHECK(json_valid(snapshot_json)),
    created_ms INTEGER NOT NULL
);
CREATE INDEX idx_dc_version_history ON dc_device_version(device_id,incarnation,revision);
CREATE TABLE dc_runtime_intent (
    device_id TEXT PRIMARY KEY REFERENCES dc_device(device_id) ON DELETE CASCADE,
    incarnation TEXT NOT NULL,
    revision INTEGER NOT NULL REFERENCES dc_config_revision(revision),
    intent TEXT NOT NULL CHECK(intent IN ('START','STOP')),
    intent_sequence INTEGER NOT NULL CHECK(intent_sequence>0),
    actor TEXT NOT NULL,
    source TEXT NOT NULL,
    recorded_ms INTEGER NOT NULL,
    outcome TEXT NOT NULL
);
CREATE TABLE dc_project_group (
    group_id TEXT PRIMARY KEY,
    parent_id TEXT REFERENCES dc_project_group(group_id),
    name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 80),
    sort_order INTEGER NOT NULL,
    revision INTEGER NOT NULL REFERENCES dc_config_revision(revision),
    UNIQUE(parent_id,name)
);
CREATE TABLE dc_group_member (
    device_id TEXT PRIMARY KEY REFERENCES dc_device(device_id) ON DELETE CASCADE,
    group_id TEXT NOT NULL REFERENCES dc_project_group(group_id),
    revision INTEGER NOT NULL REFERENCES dc_config_revision(revision)
);
CREATE INDEX idx_dc_member_group ON dc_group_member(group_id,device_id);
CREATE TABLE dc_config_template (
    template_id TEXT NOT NULL,
    version INTEGER NOT NULL CHECK(version>0),
    name TEXT NOT NULL,
    protocol TEXT NOT NULL,
    model TEXT NOT NULL,
    active INTEGER NOT NULL CHECK(active IN (0,1)),
    definition_json TEXT NOT NULL CHECK(json_valid(definition_json)),
    revision INTEGER NOT NULL REFERENCES dc_config_revision(revision),
    PRIMARY KEY(template_id,version)
);
CREATE INDEX idx_dc_template_protocol ON dc_config_template(protocol,model,version);
CREATE TABLE dc_point_semantic_interval (
    device_id TEXT NOT NULL,
    incarnation TEXT NOT NULL,
    point_id TEXT NOT NULL,
    revision INTEGER NOT NULL REFERENCES dc_config_revision(revision),
    started_ms INTEGER NOT NULL,
    semantic_hash TEXT NOT NULL,
    unit TEXT,
    PRIMARY KEY(device_id,incarnation,point_id,revision,started_ms)
);
