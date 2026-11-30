DO $egon$
BEGIN
    IF current_setting('egon_migration.role') <> 'SHARD' THEN
        RAISE EXCEPTION 'Portal avatar metadata requires the Yaoguang shard';
    END IF;

    CREATE TABLE public.yaoguang_portal_avatar_t0 (
        id                  bigint          NOT NULL PRIMARY KEY,
        tenant_id           bigint          NOT NULL CHECK (tenant_id > 0),
        create_user_id      varchar(128)    NOT NULL,
        create_time         timestamptz(6)  NOT NULL,
        update_user_id      varchar(128)    NOT NULL,
        update_time         timestamptz(6)  NOT NULL,
        deleted_at          timestamp(6),
        version             bigint          NOT NULL DEFAULT 0,
        file_id             varchar(36)     NOT NULL,
        identity_tenant_id  bigint          NOT NULL CHECK (identity_tenant_id > 0),
        owner_subject       varchar(255)    NOT NULL,
        file_name           varchar(255)    NOT NULL,
        content_type        varchar(32)     NOT NULL CHECK (content_type IN ('image/png', 'image/jpeg', 'image/gif')),
        size_bytes          bigint          NOT NULL CHECK (size_bytes BETWEEN 1 AND 2097152),
        object_key          varchar(255)    NOT NULL,
        content_sha256      varchar(64)     NOT NULL,
        CONSTRAINT uq_yaoguang_portal_avatar_file UNIQUE NULLS NOT DISTINCT (tenant_id, file_id, deleted_at)
    );

    CREATE INDEX idx_yaoguang_portal_avatar_owner
        ON public.yaoguang_portal_avatar_t0 (tenant_id, identity_tenant_id, owner_subject, create_time DESC)
        WHERE deleted_at IS NULL;
END
$egon$;
