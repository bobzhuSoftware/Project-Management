-- Baseline schema. Idempotent on purpose: it creates the tables on a fresh database, and on a
-- database created before Flyway (by Hibernate ddl-auto + the old schema.sql) it only adds the
-- columns an older copy may still lack. Enum columns carry no CHECK constraint, so adding an enum
-- value never needs a migration.

CREATE TABLE IF NOT EXISTS projects (
    id             VARCHAR(36)   NOT NULL,
    category       VARCHAR(32)   NOT NULL,
    clean_command  VARCHAR(2000),
    created_at     TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    description    VARCHAR(2000),
    name           VARCHAR(200)  NOT NULL,
    push_enabled   BOOLEAN       NOT NULL,
    root_directory VARCHAR(1000) NOT NULL,
    sort_order     INTEGER       NOT NULL,
    updated_at     TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_projects PRIMARY KEY (id),
    CONSTRAINT uq_projects_name UNIQUE (name)
);
ALTER TABLE projects ADD COLUMN IF NOT EXISTS sort_order INT DEFAULT 0 NOT NULL;
ALTER TABLE projects ADD COLUMN IF NOT EXISTS category VARCHAR(32) DEFAULT 'APPLICATION' NOT NULL;
ALTER TABLE projects ADD COLUMN IF NOT EXISTS push_enabled BOOLEAN DEFAULT TRUE NOT NULL;
ALTER TABLE projects ADD COLUMN IF NOT EXISTS clean_command VARCHAR(2000);

CREATE TABLE IF NOT EXISTS launches (
    id               VARCHAR(36)   NOT NULL,
    alias            VARCHAR(200),
    created_at       TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    name             VARCHAR(200)  NOT NULL,
    project_id       VARCHAR(36)   NOT NULL,
    reach            VARCHAR(16)   DEFAULT 'LOCAL' NOT NULL,
    share_expires_at TIMESTAMP(6) WITH TIME ZONE,
    sort_order       INTEGER       NOT NULL,
    start_command    VARCHAR(2000) NOT NULL,
    stop_command     VARCHAR(2000),
    updated_at       TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_launches PRIMARY KEY (id)
);
ALTER TABLE launches ADD COLUMN IF NOT EXISTS alias VARCHAR(200);
ALTER TABLE launches ADD COLUMN IF NOT EXISTS reach VARCHAR(16) DEFAULT 'LOCAL' NOT NULL;
ALTER TABLE launches ADD COLUMN IF NOT EXISTS share_expires_at TIMESTAMP(6) WITH TIME ZONE;

CREATE TABLE IF NOT EXISTS launch_ports (
    launch_id VARCHAR(36) NOT NULL,
    port      INTEGER,
    CONSTRAINT fk_launch_ports_launch FOREIGN KEY (launch_id) REFERENCES launches (id)
);

CREATE TABLE IF NOT EXISTS project_commands (
    id                  VARCHAR(36)   NOT NULL,
    build_for_launch_id VARCHAR(36),
    command             VARCHAR(2000) NOT NULL,
    name                VARCHAR(200)  NOT NULL,
    project_id          VARCHAR(36)   NOT NULL,
    require_stopped     BOOLEAN       NOT NULL,
    script              BOOLEAN       DEFAULT FALSE NOT NULL,
    sort_order          INTEGER       NOT NULL,
    timeout_seconds     INTEGER,
    CONSTRAINT pk_project_commands PRIMARY KEY (id)
);
ALTER TABLE project_commands ADD COLUMN IF NOT EXISTS script BOOLEAN DEFAULT FALSE NOT NULL;
ALTER TABLE project_commands ADD COLUMN IF NOT EXISTS build_for_launch_id VARCHAR(36);

-- No foreign keys: build history outlives the command that produced it.
CREATE TABLE IF NOT EXISTS build_records (
    id             VARCHAR(36)  NOT NULL,
    branch         VARCHAR(200),
    command_id     VARCHAR(36)  NOT NULL,
    command_name   VARCHAR(200) NOT NULL,
    commit_sha     VARCHAR(40),
    commit_subject VARCHAR(500),
    exit_code      INTEGER,
    finished_at    TIMESTAMP(6) WITH TIME ZONE,
    launch_id      VARCHAR(36)  NOT NULL,
    project_id     VARCHAR(36)  NOT NULL,
    started_at     TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    status         VARCHAR(16)  NOT NULL,
    CONSTRAINT pk_build_records PRIMARY KEY (id)
);
CREATE INDEX IF NOT EXISTS idx_build_records_launch ON build_records (launch_id, started_at);

CREATE TABLE IF NOT EXISTS app_settings (
    id                    INTEGER NOT NULL,
    java_home             VARCHAR(500),
    node_home             VARCHAR(500),
    scaffold_rules_seeded BOOLEAN,
    CONSTRAINT pk_app_settings PRIMARY KEY (id)
);
ALTER TABLE app_settings ADD COLUMN IF NOT EXISTS node_home VARCHAR(500);
ALTER TABLE app_settings ADD COLUMN IF NOT EXISTS scaffold_rules_seeded BOOLEAN;

CREATE TABLE IF NOT EXISTS scaffold_rules (
    id              VARCHAR(36)   NOT NULL,
    command         VARCHAR(2000) NOT NULL,
    enabled         BOOLEAN       NOT NULL,
    name            VARCHAR(200)  NOT NULL,
    require_stopped BOOLEAN       NOT NULL,
    script          BOOLEAN       NOT NULL,
    script_names    VARCHAR(500),
    sort_order      INTEGER       NOT NULL,
    stack           VARCHAR(32)   NOT NULL,
    timeout_seconds INTEGER,
    CONSTRAINT pk_scaffold_rules PRIMARY KEY (id)
);

-- project_id holds the launch / command id (historical column name).
CREATE TABLE IF NOT EXISTS runtime_state (
    project_id VARCHAR(36) NOT NULL,
    pid        BIGINT      NOT NULL,
    started_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_runtime_state PRIMARY KEY (project_id)
);

CREATE TABLE IF NOT EXISTS runtime_state_ports (
    project_id VARCHAR(36) NOT NULL,
    port       INTEGER,
    CONSTRAINT fk_runtime_state_ports_state FOREIGN KEY (project_id) REFERENCES runtime_state (project_id)
);
