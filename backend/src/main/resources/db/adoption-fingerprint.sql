-- Structural signature of public, independent of OIDs, owner and data.
-- Stable object names/definitions are sorted explicitly; creation order is ignored.
-- Do not use information_schema: its visibility filters can hide incompatible objects.
WITH signatures AS (
    SELECT jsonb_build_array('relation', c.relname, c.relkind, c.relpersistence,
               c.relrowsecurity, c.relforcerowsecurity, c.relreplident)::text AS signature
    FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public'
    UNION ALL
    SELECT jsonb_build_array('column', c.relname, a.attname,
               pg_catalog.format_type(a.atttypid, a.atttypmod), a.attnotnull,
               a.attidentity, a.attgenerated,
               pg_catalog.pg_get_expr(d.adbin, d.adrelid),
               cn.nspname, co.collname)::text
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    LEFT JOIN pg_catalog.pg_attrdef d ON d.adrelid = c.oid AND d.adnum = a.attnum
    LEFT JOIN pg_catalog.pg_collation co ON co.oid = a.attcollation
    LEFT JOIN pg_catalog.pg_namespace cn ON cn.oid = co.collnamespace
    WHERE n.nspname = 'public' AND c.relkind IN ('r','p','v','m','f')
        AND a.attnum > 0 AND NOT a.attisdropped
    UNION ALL
    SELECT jsonb_build_array('constraint', c.relname, con.conname,
               pg_catalog.pg_get_constraintdef(con.oid, false), con.convalidated)::text
    FROM pg_catalog.pg_constraint con
    JOIN pg_catalog.pg_namespace n ON n.oid = con.connamespace
    LEFT JOIN pg_catalog.pg_class c ON c.oid = con.conrelid
    WHERE n.nspname = 'public'
    UNION ALL
    SELECT jsonb_build_array('index', c.relname,
               pg_catalog.pg_get_indexdef(i.indexrelid),
               i.indisvalid, i.indisready)::text
    FROM pg_catalog.pg_index i JOIN pg_catalog.pg_class c ON c.oid = i.indexrelid
    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public'
    UNION ALL
    SELECT jsonb_build_array('type', t.typname, t.typtype, t.typcategory)::text
    FROM pg_catalog.pg_type t JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
    WHERE n.nspname = 'public'
    UNION ALL
    SELECT jsonb_build_array('enum', t.typname, e.enumlabel,
               row_number() OVER (PARTITION BY t.oid ORDER BY e.enumsortorder))::text
    FROM pg_catalog.pg_enum e JOIN pg_catalog.pg_type t ON t.oid = e.enumtypid
    JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
    WHERE n.nspname = 'public'
    UNION ALL
    SELECT jsonb_build_array('trigger', c.relname, tr.tgname, tr.tgenabled,
               pg_catalog.pg_get_triggerdef(tr.oid, false))::text
    FROM pg_catalog.pg_trigger tr JOIN pg_catalog.pg_class c ON c.oid = tr.tgrelid
    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND NOT tr.tgisinternal
    UNION ALL
    SELECT jsonb_build_array('function', p.proname,
               pg_catalog.pg_get_function_identity_arguments(p.oid),
               CASE WHEN p.prokind <> 'a' THEN pg_catalog.pg_get_functiondef(p.oid)
                   ELSE 'aggregate' END)::text
    FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
    UNION ALL
    SELECT jsonb_build_array('rule', c.relname, r.rulename,
               pg_catalog.pg_get_ruledef(r.oid, false))::text
    FROM pg_catalog.pg_rewrite r JOIN pg_catalog.pg_class c ON c.oid = r.ev_class
    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public'
    UNION ALL
    SELECT jsonb_build_array('policy', c.relname, p.polname, p.polcmd,
               p.polpermissive, p.polroles::text,
               pg_catalog.pg_get_expr(p.polqual, p.polrelid),
               pg_catalog.pg_get_expr(p.polwithcheck, p.polrelid))::text
    FROM pg_catalog.pg_policy p JOIN pg_catalog.pg_class c ON c.oid = p.polrelid
    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public'
    UNION ALL
    -- Objects outside the catalogs described above (collations, operators,
    -- text-search dictionaries, extensions, ...): even an otherwise empty
    -- schema containing one of these must not be treated as a fresh app DB.
    SELECT jsonb_build_array('other-schema-object', d.classid::regclass::text,
               pg_catalog.pg_describe_object(d.classid, d.objid, d.objsubid))::text
    FROM pg_catalog.pg_depend d
    WHERE d.refclassid = 'pg_catalog.pg_namespace'::regclass
        AND d.refobjid = 'public'::regnamespace
        AND d.classid NOT IN ('pg_catalog.pg_class'::regclass,
            'pg_catalog.pg_type'::regclass, 'pg_catalog.pg_constraint'::regclass,
            'pg_catalog.pg_proc'::regclass, 'pg_catalog.pg_trigger'::regclass,
            'pg_catalog.pg_rewrite'::regclass, 'pg_catalog.pg_policy'::regclass)
)
SELECT encode(sha256(convert_to(string_agg(signature, E'\n' ORDER BY signature COLLATE "C"),
    'UTF8')), 'hex') FROM signatures;
