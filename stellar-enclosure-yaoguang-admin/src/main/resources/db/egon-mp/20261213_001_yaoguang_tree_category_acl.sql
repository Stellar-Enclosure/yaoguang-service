-- 20261213_001 Yaoguang tree folders, knowledge categories, direct text/QA authoring, and RBAC3/ACL data permissions.
DO $egon$
BEGIN
    IF current_setting('egon_migration.role') <> 'SHARD' THEN
        RAISE EXCEPTION 'Yaoguang tree/category/ACL schema requires the Yaoguang shard';
    END IF;

    CREATE TABLE IF NOT EXISTS public.yaoguang_knowledge_category_t0 (
        id                  bigint          NOT NULL PRIMARY KEY,
        tenant_id           bigint          NOT NULL CHECK (tenant_id > 0),
        create_user_id      varchar(128)    NOT NULL,
        create_time         timestamptz(6)  NOT NULL,
        update_user_id      varchar(128)    NOT NULL,
        update_time         timestamptz(6)  NOT NULL,
        deleted_at          timestamp(6),
        version             bigint          NOT NULL DEFAULT 0,
        parent_id           bigint,
        tree_path           varchar(512)    NOT NULL DEFAULT '/',
        code                varchar(64)     NOT NULL,
        name                varchar(128)    NOT NULL,
        description         text            NOT NULL DEFAULT '',
        sort_order          integer         NOT NULL DEFAULT 0,
        status              varchar(32)     NOT NULL DEFAULT 'ACTIVE'
                            CHECK (status IN ('ACTIVE', 'DISABLED')),
        org_id              bigint,
        dept_id             bigint,
        CONSTRAINT uq_yaoguang_category_code UNIQUE NULLS NOT DISTINCT (tenant_id, code, deleted_at)
    );

    CREATE INDEX IF NOT EXISTS idx_yaoguang_category_tree
        ON public.yaoguang_knowledge_category_t0 (tenant_id, parent_id, sort_order, id)
        WHERE deleted_at IS NULL;

    CREATE TABLE IF NOT EXISTS public.yaoguang_knowledge_folder_t0 (
        id                  bigint          NOT NULL PRIMARY KEY,
        tenant_id           bigint          NOT NULL CHECK (tenant_id > 0),
        create_user_id      varchar(128)    NOT NULL,
        create_time         timestamptz(6)  NOT NULL,
        update_user_id      varchar(128)    NOT NULL,
        update_time         timestamptz(6)  NOT NULL,
        deleted_at          timestamp(6),
        version             bigint          NOT NULL DEFAULT 0,
        kb_id               bigint          NOT NULL,
        parent_id           bigint,
        tree_path           varchar(512)    NOT NULL DEFAULT '/',
        name                varchar(128)    NOT NULL,
        sort_order          integer         NOT NULL DEFAULT 0,
        access_mode         varchar(32)     NOT NULL DEFAULT 'INHERIT'
                            CHECK (access_mode IN ('INHERIT', 'PUBLIC_TENANT', 'RESTRICTED')),
        org_id              bigint,
        dept_id             bigint,
        CONSTRAINT fk_yaoguang_folder_kb FOREIGN KEY (tenant_id, kb_id)
            REFERENCES public.yaoguang_knowledge_base_t0 (tenant_id, id)
            ON UPDATE RESTRICT ON DELETE RESTRICT
    );

    CREATE INDEX IF NOT EXISTS idx_yaoguang_folder_kb_tree
        ON public.yaoguang_knowledge_folder_t0 (tenant_id, kb_id, parent_id, sort_order, id)
        WHERE deleted_at IS NULL;

    CREATE INDEX IF NOT EXISTS idx_yaoguang_folder_path
        ON public.yaoguang_knowledge_folder_t0 (tenant_id, kb_id, tree_path)
        WHERE deleted_at IS NULL;

    CREATE TABLE IF NOT EXISTS public.yaoguang_knowledge_acl_t0 (
        id                  bigint          NOT NULL PRIMARY KEY,
        tenant_id           bigint          NOT NULL CHECK (tenant_id > 0),
        create_user_id      varchar(128)    NOT NULL,
        create_time         timestamptz(6)  NOT NULL,
        update_user_id      varchar(128)    NOT NULL,
        update_time         timestamptz(6)  NOT NULL,
        deleted_at          timestamp(6),
        version             bigint          NOT NULL DEFAULT 0,
        kb_id               bigint          NOT NULL,
        resource_type       varchar(32)     NOT NULL
                            CHECK (resource_type IN ('KB', 'FOLDER', 'DOCUMENT')),
        resource_id         bigint          NOT NULL,
        principal_type      varchar(32)     NOT NULL
                            CHECK (principal_type IN ('TENANT_ALL', 'ORG', 'ORG_AND_SUB', 'DEPT', 'DEPT_AND_SUB', 'ROLE', 'USER')),
        principal_id        varchar(128)    NOT NULL,
        principal_name      varchar(255)    NOT NULL DEFAULT '',
        permission_level    varchar(32)     NOT NULL
                            CHECK (permission_level IN ('READER', 'EDITOR', 'MANAGER')),
        CONSTRAINT uq_yaoguang_acl_binding
            UNIQUE NULLS NOT DISTINCT (tenant_id, resource_type, resource_id, principal_type, principal_id, deleted_at)
    );

    CREATE INDEX IF NOT EXISTS idx_yaoguang_acl_resource
        ON public.yaoguang_knowledge_acl_t0 (tenant_id, kb_id, resource_type, resource_id)
        WHERE deleted_at IS NULL;

    CREATE INDEX IF NOT EXISTS idx_yaoguang_acl_principal
        ON public.yaoguang_knowledge_acl_t0 (tenant_id, principal_type, principal_id)
        WHERE deleted_at IS NULL;

    -- Extend existing knowledge base table with RBAC3 org/dept ownership and visibility mode
    ALTER TABLE public.yaoguang_knowledge_base_t0
        ADD COLUMN IF NOT EXISTS org_id      bigint,
        ADD COLUMN IF NOT EXISTS dept_id     bigint,
        ADD COLUMN IF NOT EXISTS visibility  varchar(32) NOT NULL DEFAULT 'PRIVATE';

    -- Extend existing knowledge document table with tree folder, category, text/QA authoring, and data permission fields
    ALTER TABLE public.yaoguang_knowledge_document_t0
        ADD COLUMN IF NOT EXISTS org_id      bigint,
        ADD COLUMN IF NOT EXISTS dept_id     bigint,
        ADD COLUMN IF NOT EXISTS folder_id   bigint,
        ADD COLUMN IF NOT EXISTS category_id bigint,
        ADD COLUMN IF NOT EXISTS title       varchar(255) NOT NULL DEFAULT '',
        ADD COLUMN IF NOT EXISTS source_type varchar(32)  NOT NULL DEFAULT 'FILE',
        ADD COLUMN IF NOT EXISTS tags        jsonb        NOT NULL DEFAULT '[]'::jsonb,
        ADD COLUMN IF NOT EXISTS rag_enabled boolean      NOT NULL DEFAULT true,
        ADD COLUMN IF NOT EXISTS access_mode varchar(32)  NOT NULL DEFAULT 'INHERIT';

    CREATE INDEX IF NOT EXISTS idx_yaoguang_doc_folder_category
        ON public.yaoguang_knowledge_document_t0 (tenant_id, kb_id, folder_id, category_id)
        WHERE deleted_at IS NULL;

    CREATE INDEX IF NOT EXISTS idx_yaoguang_doc_org_dept
        ON public.yaoguang_knowledge_document_t0 (tenant_id, org_id, dept_id)
        WHERE deleted_at IS NULL;

    -- Extend existing chunk table for SQL-level data-scope & folder/category pushdown in pgvector retrieval
    ALTER TABLE public.yaoguang_knowledge_chunk_t0
        ADD COLUMN IF NOT EXISTS folder_id   bigint,
        ADD COLUMN IF NOT EXISTS category_id bigint,
        ADD COLUMN IF NOT EXISTS org_id      bigint,
        ADD COLUMN IF NOT EXISTS dept_id     bigint;

    CREATE INDEX IF NOT EXISTS idx_yaoguang_chunk_scope_filter
        ON public.yaoguang_knowledge_chunk_t0 (tenant_id, kb_id, folder_id, category_id)
        WHERE deleted_at IS NULL;

    -- Extend existing wiki page table with org/dept/category metadata
    ALTER TABLE public.yaoguang_wiki_page_t0
        ADD COLUMN IF NOT EXISTS org_id      bigint,
        ADD COLUMN IF NOT EXISTS dept_id     bigint,
        ADD COLUMN IF NOT EXISTS category_id bigint;
END
$egon$;
