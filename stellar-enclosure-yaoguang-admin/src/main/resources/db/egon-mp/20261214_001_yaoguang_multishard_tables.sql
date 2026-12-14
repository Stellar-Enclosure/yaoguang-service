-- 20261214_001 Yaoguang unified EgonModel org_id/dept_id alignment and multi-shard physical table expansion (t1..t7).
DO $egon$
DECLARE
    suffix text;
    logical_table text;
BEGIN
    IF current_setting('egon_migration.role') <> 'SHARD' THEN
        RAISE EXCEPTION 'Yaoguang multi-shard schema requires the Yaoguang shard role';
    END IF;

    FOREACH logical_table IN ARRAY ARRAY[
        'yaoguang_idempotency_record',
        'yaoguang_audit_log',
        'yaoguang_knowledge_base',
        'yaoguang_knowledge_document',
        'yaoguang_knowledge_revision',
        'yaoguang_knowledge_chunk',
        'yaoguang_knowledge_job',
        'yaoguang_wiki_page',
        'yaoguang_wiki_revision',
        'yaoguang_portal_avatar',
        'yaoguang_knowledge_category',
        'yaoguang_knowledge_folder',
        'yaoguang_knowledge_acl'
    ] LOOP
        EXECUTE format(
            'ALTER TABLE public.%1$s_t0 ADD COLUMN IF NOT EXISTS org_id bigint DEFAULT 0, ADD COLUMN IF NOT EXISTS dept_id bigint DEFAULT 0',
            logical_table
        );
        EXECUTE format(
            'UPDATE public.%1$s_t0 SET org_id = COALESCE(org_id, 0), dept_id = COALESCE(dept_id, 0) WHERE org_id IS NULL OR dept_id IS NULL',
            logical_table
        );
        EXECUTE format(
            'ALTER TABLE public.%1$s_t0 ALTER COLUMN org_id SET DEFAULT 0, ALTER COLUMN org_id SET NOT NULL, ALTER COLUMN dept_id SET DEFAULT 0, ALTER COLUMN dept_id SET NOT NULL',
            logical_table
        );
    END LOOP;

    FOREACH suffix IN ARRAY ARRAY['t1', 't2', 't3', 't4', 't5', 't6', 't7'] LOOP
        FOREACH logical_table IN ARRAY ARRAY[
            'yaoguang_idempotency_record',
            'yaoguang_audit_log',
            'yaoguang_knowledge_base',
            'yaoguang_knowledge_document',
            'yaoguang_knowledge_revision',
            'yaoguang_knowledge_chunk',
            'yaoguang_knowledge_job',
            'yaoguang_wiki_page',
            'yaoguang_wiki_revision',
            'yaoguang_portal_avatar',
            'yaoguang_knowledge_category',
            'yaoguang_knowledge_folder',
            'yaoguang_knowledge_acl'
        ] LOOP
            EXECUTE format(
                'CREATE TABLE IF NOT EXISTS public.%1$s_%2$s (LIKE public.%1$s_t0 INCLUDING ALL)',
                logical_table,
                suffix
            );
        END LOOP;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_knowledge_document_kb_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_document_%1$s ADD CONSTRAINT fk_knowledge_document_kb_%1$s FOREIGN KEY (tenant_id, kb_id) REFERENCES public.yaoguang_knowledge_base_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_knowledge_revision_doc_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_revision_%1$s ADD CONSTRAINT fk_knowledge_revision_doc_%1$s FOREIGN KEY (tenant_id, document_id) REFERENCES public.yaoguang_knowledge_document_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_knowledge_revision_kb_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_revision_%1$s ADD CONSTRAINT fk_knowledge_revision_kb_%1$s FOREIGN KEY (tenant_id, kb_id) REFERENCES public.yaoguang_knowledge_base_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_knowledge_chunk_revision_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_chunk_%1$s ADD CONSTRAINT fk_knowledge_chunk_revision_%1$s FOREIGN KEY (tenant_id, kb_id, revision_id) REFERENCES public.yaoguang_knowledge_revision_%1$s (tenant_id, kb_id, id) ON UPDATE RESTRICT ON DELETE CASCADE',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_knowledge_chunk_kb_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_chunk_%1$s ADD CONSTRAINT fk_knowledge_chunk_kb_%1$s FOREIGN KEY (tenant_id, kb_id) REFERENCES public.yaoguang_knowledge_base_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_knowledge_job_kb_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_job_%1$s ADD CONSTRAINT fk_knowledge_job_kb_%1$s FOREIGN KEY (tenant_id, kb_id) REFERENCES public.yaoguang_knowledge_base_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_wiki_page_kb_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_wiki_page_%1$s ADD CONSTRAINT fk_wiki_page_kb_%1$s FOREIGN KEY (tenant_id, kb_id) REFERENCES public.yaoguang_knowledge_base_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_wiki_revision_page_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_wiki_revision_%1$s ADD CONSTRAINT fk_wiki_revision_page_%1$s FOREIGN KEY (tenant_id, page_id) REFERENCES public.yaoguang_wiki_page_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_wiki_revision_kb_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_wiki_revision_%1$s ADD CONSTRAINT fk_wiki_revision_kb_%1$s FOREIGN KEY (tenant_id, kb_id) REFERENCES public.yaoguang_knowledge_base_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_yaoguang_folder_kb_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_folder_%1$s ADD CONSTRAINT fk_yaoguang_folder_kb_%1$s FOREIGN KEY (tenant_id, kb_id) REFERENCES public.yaoguang_knowledge_base_%1$s (tenant_id, id) ON UPDATE RESTRICT ON DELETE RESTRICT',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_knowledge_document_active_rev_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_knowledge_document_%1$s ADD CONSTRAINT fk_knowledge_document_active_rev_%1$s FOREIGN KEY (tenant_id, kb_id, id, active_revision_id) REFERENCES public.yaoguang_knowledge_revision_%1$s (tenant_id, kb_id, document_id, id) DEFERRABLE INITIALLY DEFERRED',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_wiki_page_current_rev_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_wiki_page_%1$s ADD CONSTRAINT fk_wiki_page_current_rev_%1$s FOREIGN KEY (tenant_id, kb_id, id, current_revision_id) REFERENCES public.yaoguang_wiki_revision_%1$s (tenant_id, kb_id, page_id, id) DEFERRABLE INITIALLY DEFERRED',
                suffix
            );
        END IF;

        IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_wiki_page_published_rev_' || suffix) THEN
            EXECUTE format(
                'ALTER TABLE public.yaoguang_wiki_page_%1$s ADD CONSTRAINT fk_wiki_page_published_rev_%1$s FOREIGN KEY (tenant_id, kb_id, id, published_revision_id) REFERENCES public.yaoguang_wiki_revision_%1$s (tenant_id, kb_id, page_id, id) DEFERRABLE INITIALLY DEFERRED',
                suffix
            );
        END IF;
    END LOOP;
END
$egon$;
