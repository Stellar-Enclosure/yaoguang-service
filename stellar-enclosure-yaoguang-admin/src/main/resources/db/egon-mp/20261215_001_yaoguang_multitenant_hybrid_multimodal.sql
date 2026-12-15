-- 20261215_001 Yaoguang multi-tenant official public KB scope, Ceph S3 object storage decoupling,
-- weighted tsvector GIN + pgvector HNSW hybrid search indexes, and multimodal knowledge asset tables (t0..t7).
DO $egon$
DECLARE
    suffix text;
    con_record record;
BEGIN
    IF current_setting('egon_migration.role') <> 'SHARD' THEN
        RAISE EXCEPTION 'Yaoguang multitenant hybrid multimodal schema requires the Yaoguang shard role';
    END IF;

    IF to_regclass('public.yaoguang_knowledge_base_t0') IS NOT NULL THEN
        CREATE TABLE IF NOT EXISTS public.yaoguang_knowledge_asset_t0 (
            id                      bigint          NOT NULL PRIMARY KEY,
            tenant_id               bigint          NOT NULL CHECK (tenant_id > 0),
            org_id                  bigint          NOT NULL DEFAULT 0,
            dept_id                 bigint          NOT NULL DEFAULT 0,
            create_user_id          varchar(128)    NOT NULL,
            create_time             timestamptz(6)  NOT NULL,
            update_user_id          varchar(128)    NOT NULL,
            update_time             timestamptz(6)  NOT NULL,
            deleted_at              timestamp(6),
            version                 bigint          NOT NULL DEFAULT 0,
            kb_id                   bigint          NOT NULL,
            document_id             bigint          NOT NULL,
            document_revision_id    bigint          NOT NULL,
            asset_kind              varchar(32)     NOT NULL DEFAULT 'STANDALONE_IMAGE'
                                    CHECK (asset_kind IN ('STANDALONE_IMAGE', 'PDF_EMBEDDED', 'PDF_PAGE_RENDER', 'OFFICE_EMBEDDED', 'INLINE_PASTED')),
            file_name               varchar(255)    NOT NULL DEFAULT '',
            mime_type               varchar(128)    NOT NULL DEFAULT 'image/png',
            storage_type            varchar(16)     NOT NULL DEFAULT 'INLINE'
                                    CHECK (storage_type IN ('INLINE', 'S3')),
            storage_key             varchar(512),
            raw_bytes               bytea,
            byte_size               bigint          NOT NULL DEFAULT 0 CHECK (byte_size >= 0),
            width                   integer,
            height                  integer,
            page_no                 integer,
            asset_index             integer         NOT NULL DEFAULT 0,
            sha256                  varchar(64)     NOT NULL DEFAULT '',
            surrounding_caption     text            NOT NULL DEFAULT '',
            ocr_text                text            NOT NULL DEFAULT '',
            visual_summary          text            NOT NULL DEFAULT '',
            CONSTRAINT uq_knowledge_asset_tenant_id_t0 UNIQUE (tenant_id, id),
            CONSTRAINT chk_knowledge_asset_storage_t0 CHECK (
                (storage_type = 'INLINE' AND raw_bytes IS NOT NULL)
                OR (storage_type = 'S3' AND storage_key IS NOT NULL)
            )
        );
    END IF;

    FOREACH suffix IN ARRAY ARRAY['t0', 't1', 't2', 't3', 't4', 't5', 't6', 't7'] LOOP
        IF to_regclass(format('public.yaoguang_knowledge_base_%1$s', suffix)) IS NOT NULL THEN
            EXECUTE 'CREATE' || ' TABLE IF NOT EXISTS ' || format(
                'public.yaoguang_knowledge_asset_%1$s ('
                || 'id bigint NOT NULL PRIMARY KEY, '
                || 'tenant_id bigint NOT NULL CHECK (tenant_id > 0), '
                || 'org_id bigint NOT NULL DEFAULT 0, '
                || 'dept_id bigint NOT NULL DEFAULT 0, '
                || 'create_user_id varchar(128) NOT NULL, '
                || 'create_time timestamptz(6) NOT NULL, '
                || 'update_user_id varchar(128) NOT NULL, '
                || 'update_time timestamptz(6) NOT NULL, '
                || 'deleted_at timestamp(6), '
                || 'version bigint NOT NULL DEFAULT 0, '
                || 'kb_id bigint NOT NULL, '
                || 'document_id bigint NOT NULL, '
                || 'document_revision_id bigint NOT NULL, '
                || 'asset_kind varchar(32) NOT NULL DEFAULT ''STANDALONE_IMAGE'' '
                || 'CHECK (asset_kind IN (''STANDALONE_IMAGE'', ''PDF_EMBEDDED'', ''PDF_PAGE_RENDER'', ''OFFICE_EMBEDDED'', ''INLINE_PASTED'')), '
                || 'file_name varchar(255) NOT NULL DEFAULT '''', '
                || 'mime_type varchar(128) NOT NULL DEFAULT ''image/png'', '
                || 'storage_type varchar(16) NOT NULL DEFAULT ''INLINE'' CHECK (storage_type IN (''INLINE'', ''S3'')), '
                || 'storage_key varchar(512), '
                || 'raw_bytes bytea, '
                || 'byte_size bigint NOT NULL DEFAULT 0 CHECK (byte_size >= 0), '
                || 'width integer, '
                || 'height integer, '
                || 'page_no integer, '
                || 'asset_index integer NOT NULL DEFAULT 0, '
                || 'sha256 varchar(64) NOT NULL DEFAULT '''', '
                || 'surrounding_caption text NOT NULL DEFAULT '''', '
                || 'ocr_text text NOT NULL DEFAULT '''', '
                || 'visual_summary text NOT NULL DEFAULT '''', '
                || 'CONSTRAINT uq_knowledge_asset_tenant_id_%1$s UNIQUE (tenant_id, id), '
                || 'CONSTRAINT chk_knowledge_asset_storage_%1$s CHECK ((storage_type = ''INLINE'' AND raw_bytes IS NOT NULL) OR (storage_type = ''S3'' AND storage_key IS NOT NULL))'
                || ')',
                suffix
            );

            EXECUTE format(
                'CREATE INDEX IF NOT EXISTS idx_yaoguang_asset_rev_%1$s ON public.yaoguang_knowledge_asset_%1$s (tenant_id, kb_id, document_revision_id, asset_index, id) WHERE deleted_at IS NULL',
                suffix
            );

            EXECUTE format(
                'CREATE INDEX IF NOT EXISTS idx_yaoguang_asset_doc_%1$s ON public.yaoguang_knowledge_asset_%1$s (tenant_id, kb_id, document_id, id) WHERE deleted_at IS NULL',
                suffix
            );

            IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_knowledge_asset_kb_' || suffix) THEN
                EXECUTE format(
                    'ALTER TABLE public.yaoguang_knowledge_asset_%1$s ADD CONSTRAINT fk_knowledge_asset_kb_%1$s FOREIGN KEY (tenant_id, kb_id) REFERENCES public.yaoguang_knowledge_base_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                    suffix
                );
            END IF;

            -- 1. Knowledge base: kb_scope (TENANT_PRIVATE vs PLATFORM_PUBLIC), vision_model, smart chunking defaults
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_base_%1$s '
                || 'ADD COLUMN IF NOT EXISTS kb_scope varchar(32) NOT NULL DEFAULT ''TENANT_PRIVATE'', '
                || 'ADD COLUMN IF NOT EXISTS vision_model varchar(128), '
                || 'ADD COLUMN IF NOT EXISTS chunk_strategy varchar(32) NOT NULL DEFAULT ''AUTO'', '
                || 'ADD COLUMN IF NOT EXISTS chunk_size integer NOT NULL DEFAULT 800, '
                || 'ADD COLUMN IF NOT EXISTS chunk_overlap integer NOT NULL DEFAULT 120',
                suffix
            );

            IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_yaoguang_kb_scope_' || suffix) THEN
                EXECUTE format(
                    'ALTER TABLE public.yaoguang_knowledge_base_%1$s ADD CONSTRAINT chk_yaoguang_kb_scope_%1$s CHECK (kb_scope IN (''TENANT_PRIVATE'', ''PLATFORM_PUBLIC''))',
                    suffix
                );
            END IF;

            EXECUTE format(
                'CREATE INDEX IF NOT EXISTS idx_yaoguang_kb_scope_%1$s ON public.yaoguang_knowledge_base_%1$s (tenant_id, kb_scope, create_time DESC, id DESC) WHERE deleted_at IS NULL',
                suffix
            );

            -- 2. Knowledge document: asset_count and optional per-document chunk_strategy
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_document_%1$s '
                || 'ADD COLUMN IF NOT EXISTS asset_count integer NOT NULL DEFAULT 0, '
                || 'ADD COLUMN IF NOT EXISTS chunk_strategy varchar(32)',
                suffix
            );

            -- 3. Knowledge revision: S3 storage decoupling & 100 MiB upload ceiling
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_revision_%1$s '
                || 'ADD COLUMN IF NOT EXISTS storage_type varchar(16) NOT NULL DEFAULT ''INLINE'', '
                || 'ADD COLUMN IF NOT EXISTS storage_key varchar(512), '
                || 'ALTER COLUMN raw_bytes DROP NOT NULL',
                suffix
            );

            FOR con_record IN
                SELECT c.conname
                FROM pg_constraint c
                JOIN pg_class rel ON rel.oid = c.conrelid
                JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
                WHERE nsp.nspname = 'public'
                  AND rel.relname = 'yaoguang_knowledge_revision_' || suffix
                  AND c.contype = 'c'
                  AND pg_get_constraintdef(c.oid) LIKE '%20971520%'
            LOOP
                EXECUTE format(
                    'ALTER TABLE public.yaoguang_knowledge_revision_%1$s DROP CONSTRAINT %2$I',
                    suffix,
                    con_record.conname
                );
            END LOOP;

            IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_revision_byte_count_v2_' || suffix) THEN
                EXECUTE format(
                    'ALTER TABLE public.yaoguang_knowledge_revision_%1$s ADD CONSTRAINT chk_revision_byte_count_v2_%1$s CHECK (byte_count > 0 AND byte_count <= 104857600)',
                    suffix
                );
            END IF;

            IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_revision_storage_v2_' || suffix) THEN
                EXECUTE format(
                    'ALTER TABLE public.yaoguang_knowledge_revision_%1$s ADD CONSTRAINT chk_revision_storage_v2_%1$s CHECK ((storage_type = ''INLINE'' AND raw_bytes IS NOT NULL) OR (storage_type = ''S3'' AND storage_key IS NOT NULL))',
                    suffix
                );
            END IF;

            -- 4. Knowledge chunk: multimodal columns, weighted tsvector GIN index, and 1024/1536d HNSW vector indexes
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_chunk_%1$s '
                || 'ADD COLUMN IF NOT EXISTS modality varchar(16) NOT NULL DEFAULT ''TEXT'', '
                || 'ADD COLUMN IF NOT EXISTS asset_id bigint, '
                || 'ADD COLUMN IF NOT EXISTS page_no integer, '
                || 'ADD COLUMN IF NOT EXISTS heading_path varchar(512), '
                || 'ADD COLUMN IF NOT EXISTS search_tsv tsvector',
                suffix
            );

            IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_chunk_modality_' || suffix) THEN
                EXECUTE format(
                    'ALTER TABLE public.yaoguang_knowledge_chunk_%1$s ADD CONSTRAINT chk_chunk_modality_%1$s CHECK (modality IN (''TEXT'', ''IMAGE'', ''TABLE''))',
                    suffix
                );
            END IF;

            EXECUTE format(
                'UPDATE public.yaoguang_knowledge_chunk_%1$s SET search_tsv = to_tsvector(''simple'', coalesce(content, '''')) WHERE search_tsv IS NULL',
                suffix
            );

            EXECUTE format(
                'CREATE INDEX IF NOT EXISTS idx_yaoguang_chunk_tsv_%1$s ON public.yaoguang_knowledge_chunk_%1$s USING gin (search_tsv) WHERE deleted_at IS NULL',
                suffix
            );

            EXECUTE format(
                'CREATE INDEX IF NOT EXISTS idx_yaoguang_chunk_hnsw_1024_%1$s ON public.yaoguang_knowledge_chunk_%1$s USING hnsw ((embedding::vector(1024)) vector_cosine_ops) WHERE deleted_at IS NULL AND dimensions = 1024',
                suffix
            );

            EXECUTE format(
                'CREATE INDEX IF NOT EXISTS idx_yaoguang_chunk_hnsw_1536_%1$s ON public.yaoguang_knowledge_chunk_%1$s USING hnsw ((embedding::vector(1536)) vector_cosine_ops) WHERE deleted_at IS NULL AND dimensions = 1536',
                suffix
            );

            -- 5. Knowledge job: extend stage check constraint for multimodal pipeline stages
            FOR con_record IN
                SELECT c.conname
                FROM pg_constraint c
                JOIN pg_class rel ON rel.oid = c.conrelid
                JOIN pg_namespace nsp ON nsp.oid = rel.relnamespace
                WHERE nsp.nspname = 'public'
                  AND rel.relname = 'yaoguang_knowledge_job_' || suffix
                  AND c.contype = 'c'
                  AND pg_get_constraintdef(c.oid) LIKE '%PARSE%'
                  AND pg_get_constraintdef(c.oid) NOT LIKE '%VISION_EXTRACT%'
            LOOP
                EXECUTE format(
                    'ALTER TABLE public.yaoguang_knowledge_job_%1$s DROP CONSTRAINT %2$I',
                    suffix,
                    con_record.conname
                );
            END LOOP;

            IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_job_stage_v2_' || suffix) THEN
                EXECUTE format(
                    'ALTER TABLE public.yaoguang_knowledge_job_%1$s ADD CONSTRAINT chk_job_stage_v2_%1$s CHECK (stage IN (''QUEUED'', ''PARSE'', ''EXTRACT'', ''VISION_EXTRACT'', ''CHUNK'', ''EMBED'', ''INDEX'', ''GENERATE'', ''PUBLISH'', ''DONE''))',
                    suffix
                );
            END IF;
        END IF;
    END LOOP;
END
$egon$;
